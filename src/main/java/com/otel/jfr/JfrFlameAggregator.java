package com.otel.jfr;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordedThread;

/**
 * Aggregation mode: buffers execution samples per thread over the flush window
 * and merges them into one weighted call tree before emitting anything.
 * Node identity is the frame name along the path from
 * the root; weight is the sample count, never a duration.
 *
 * <p>Per window it emits:
 *
 * <ul>
 *   <li>one {@code jfr.flame.node} log record per tree node --
 *       {@code thread | frame | parent_frame | value} plus path, depth and
 *       self count -- so a dashboard can read the tree with no OPAL re-aggregation;
 *   <li>optionally, one merged trace per thread whose span widths are
 *       proportional to sample count, so Trace Explorer's flame chart draws
 *       an aggregated flame graph for the window.
 * </ul>
 *
 * <p>Replaces the one-trace-per-sample span output when enabled.
 */
final class JfrFlameAggregator {

  private static final java.util.logging.Logger LOG =
      java.util.logging.Logger.getLogger(JfrFlameAggregator.class.getName());

  private static final AttributeKey<String> EVENT_NAME = AttributeKey.stringKey("event.name");
  private static final AttributeKey<String> THREAD_NAME = AttributeKey.stringKey("jfr.thread.name");
  private static final AttributeKey<String> SAMPLE_TYPE = AttributeKey.stringKey("jfr.sample.type");
  private static final AttributeKey<String> FRAME = AttributeKey.stringKey("jfr.flame.frame");
  /** APP / LIB / JDK / OTHER, see {@link JfrFrames.Category}. */
  private static final AttributeKey<String> CATEGORY = AttributeKey.stringKey("jfr.flame.category");
  private static final AttributeKey<String> PARENT = AttributeKey.stringKey("jfr.flame.parent_frame");
  private static final AttributeKey<String> PATH = AttributeKey.stringKey("jfr.flame.path");
  private static final AttributeKey<Long> DEPTH = AttributeKey.longKey("jfr.flame.depth");
  private static final AttributeKey<Long> VALUE = AttributeKey.longKey("jfr.flame.value");
  private static final AttributeKey<Long> SELF = AttributeKey.longKey("jfr.flame.self_value");
  private static final AttributeKey<Long> TOTAL = AttributeKey.longKey("jfr.flame.thread_total");
  private static final AttributeKey<Long> INTERVAL_MS = AttributeKey.longKey("jfr.interval.ms");
  private static final AttributeKey<String> CODE_FUNCTION = AttributeKey.stringKey("code.function");
  private static final AttributeKey<Boolean> SYNTHETIC_DURATION =
      AttributeKey.booleanKey("jfr.synthetic_duration");
  private static final AttributeKey<Boolean> AGGREGATED = AttributeKey.booleanKey("jfr.aggregated");

  /** Frames kept per sample (outermost callers dropped beyond this). */
  private static final int MAX_FRAMES = 64;

  /** Tree nodes kept per window across all threads; deeper new paths stop growing beyond it. */
  private static final int MAX_NODES_PER_WINDOW = 20000;

  private final Logger logger;
  private final Tracer tracer;
  private final boolean tracesEnabled;
  private final long maxTraceSpans;
  private final long samplingPeriodMs;
  /** Window length reported on records (jfr.interval.ms) and used to gate flushes. */
  private final long intervalMs;
  private final boolean mergeThreads;
  private final ThreadNameNormalizer normalizer;
  private final JfrFrames.Format frameFormat;
  private final List<String> appPackages;
  /** Paces log/span emission so the SDK batch queues never drop tree nodes. */
  private final JfrExportPacer pacer;

  /** How often flush() is called by the recording manager. */
  private final long flushTickMs;

  private final Object lock = new Object();
  private Map<String, Node> roots = new HashMap<>();
  private int nodeCount = 0;
  private Instant windowStart = Instant.now();
  private volatile boolean emitErrorReported = false;

  JfrFlameAggregator(
      OpenTelemetry openTelemetry,
      boolean normalizeThreadNames,
      long intervalMs,
      long samplingPeriodMs,
      boolean tracesEnabled,
      long maxTraceSpans,
      long windowMs,
      boolean mergeThreads,
      JfrFrames.Format frameFormat,
      long maxRecordsPerSecond,
      List<String> appPackages) {
    Logger lg = null;
    try {
      lg = openTelemetry.getLogsBridge().get("com.otel.jfr");
    } catch (RuntimeException | LinkageError t) {
      LOG.log(
          java.util.logging.Level.WARNING,
          "otel-jfr-extension: logs bridge unavailable; jfr.flame.node logs disabled",
          t);
    }
    this.logger = lg;
    this.tracer = openTelemetry.getTracer("com.otel.jfr");
    this.tracesEnabled = tracesEnabled;
    this.maxTraceSpans = Math.max(0L, maxTraceSpans);
    this.samplingPeriodMs = Math.max(1L, samplingPeriodMs);
    // windowMs <= 0 means one window per flush tick (the previous behaviour).
    this.intervalMs = windowMs > 0 ? Math.max(windowMs, intervalMs) : intervalMs;
    this.flushTickMs = intervalMs;
    this.mergeThreads = mergeThreads;
    this.normalizer = normalizeThreadNames ? new ThreadNameNormalizer() : null;
    this.frameFormat = frameFormat;
    this.appPackages = appPackages;
    this.pacer = new JfrExportPacer(maxRecordsPerSecond);
  }

  void onSample(RecordedEvent event) {
    RecordedStackTrace stackTrace = event.getStackTrace();
    if (stackTrace == null) {
      return;
    }
    List<RecordedFrame> frames = stackTrace.getFrames();
    if (frames.isEmpty()) {
      return;
    }
    String sampleType =
        "jdk.NativeMethodSample".equals(event.getEventType().getName()) ? "native" : "java";
    String thread = threadName(event);
    int n = Math.min(frames.size(), MAX_FRAMES);

    synchronized (lock) {
      String rootKey = thread + '\u0000' + sampleType;
      Node node = roots.get(rootKey);
      if (node == null) {
        node = new Node(thread, null, sampleType);
        roots.put(rootKey, node);
      }
      node.value++;
      // A stack JFR cut at its stack depth has lost its outermost callers; hang it
      // under one synthetic root instead of letting each cut point become a root.
      if (stackTrace.isTruncated() || frames.size() > MAX_FRAMES) {
        Node truncated = child(node, JfrFrames.TRUNCATED_ROOT, sampleType, JfrFrames.Category.OTHER);
        if (truncated != null) {
          node = truncated;
          node.value++;
        }
      }
      // JFR frames are innermost-first; walk outermost -> leaf.
      for (int i = n - 1; i >= 0; i--) {
        RecordedFrame frame = frames.get(i);
        Node child = child(node, frameName(frame), sampleType, null);
        if (child == null) {
          break; // stop descending; counted as self time of the deepest kept node
        }
        if (child.category == null) {
          // Same frame name => same class, so the first frame seen decides.
          child.category = JfrFrames.category(frame, appPackages);
        }
        child.value++;
        node = child;
      }
      node.self++;
    }
  }

  /** Existing or new child; null once the per-window node budget is spent. Caller holds lock. */
  private Node child(Node node, String name, String sampleType, JfrFrames.Category category) {
    Node child = node.children.get(name);
    if (child == null) {
      if (nodeCount >= MAX_NODES_PER_WINDOW) {
        return null;
      }
      child = new Node(name, node, sampleType);
      child.category = category;
      node.children.put(name, child);
      nodeCount++;
    }
    return child;
  }

  /** Emits and resets the current window's trees once the window has elapsed. */
  void flush() {
    flush(false);
  }

  /**
   * Emits and resets the current window's trees. Without {@code force}, a tick that
   * arrives before the aggregation window has elapsed is a no-op, so samples keep
   * accumulating (half a tick of slack absorbs scheduler jitter).
   */
  void flush(boolean force) {
    Map<String, Node> snapshot;
    Instant start;
    synchronized (lock) {
      long elapsedMs = Instant.now().toEpochMilli() - windowStart.toEpochMilli();
      if (!force && elapsedMs + flushTickMs / 2 < intervalMs) {
        return;
      }
      snapshot = roots;
      start = windowStart;
      roots = new HashMap<>();
      nodeCount = 0;
      windowStart = Instant.now();
    }
    if (snapshot.isEmpty()) {
      return;
    }
    Instant now = Instant.now();
    long[] spanBudget = {maxTraceSpans};
    // The final drain at shutdown is not paced: it must not hold up JVM exit.
    paced = !force;
    pacer.reset();
    try {
      for (Node threadRoot : snapshot.values()) {
        for (Node top : sorted(threadRoot)) {
          emitLogs(threadRoot, top, "", "", 0, now);
        }
        if (!mergeThreads && tracesEnabled && spanBudget[0] > 0) {
          emitTrace(threadRoot, start, spanBudget);
        }
      }
      if (mergeThreads && tracesEnabled && spanBudget[0] > 0) {
        emitTrace(mergeAll(snapshot), start, spanBudget);
      }
    } catch (RuntimeException ex) {
      if (!emitErrorReported) {
        emitErrorReported = true;
        LOG.log(
            java.util.logging.Level.WARNING,
            "otel-jfr-extension: flame aggregate emission failed; further failures suppressed",
            ex);
      }
    }
  }

  private void emitLogs(Node threadRoot, Node node, String parent, String parentPath, int depth,
      Instant now) {
    String path = parentPath.isEmpty() ? node.name : parentPath + ';' + node.name;
    if (logger != null) {
      logger
          .logRecordBuilder()
          .setTimestamp(now)
          .setSeverity(Severity.INFO)
          .setBody(path)
          .setAttribute(EVENT_NAME, "jfr.flame.node")
          .setAttribute(THREAD_NAME, threadRoot.name)
          .setAttribute(SAMPLE_TYPE, threadRoot.sampleType)
          .setAttribute(FRAME, node.name)
          .setAttribute(CATEGORY, categoryName(node))
          .setAttribute(PARENT, parent)
          .setAttribute(PATH, path)
          .setAttribute(DEPTH, (long) depth)
          .setAttribute(VALUE, node.value)
          .setAttribute(SELF, node.self)
          .setAttribute(TOTAL, threadRoot.value)
          .setAttribute(INTERVAL_MS, intervalMs)
          .emit();
      tick();
    }
    for (Node child : node.children.values()) {
      emitLogs(threadRoot, child, node.name, path, depth + 1, now);
    }
  }

  /**
   * One trace per thread per window. Each span lasts value x sampling period and
   * children are laid out back-to-back, heaviest first, so the trace flame chart
   * renders the merged tree with widths proportional to sample count.
   */
  private void emitTrace(Node threadRoot, Instant start, long[] budget) {
    long startNanos = toNanos(start);
    budget[0]--;
    Span root =
        tracer
            .spanBuilder("jfr.flame: " + threadRoot.name)
            .setParent(Context.root())
            .setSpanKind(SpanKind.INTERNAL)
            .setStartTimestamp(startNanos, TimeUnit.NANOSECONDS)
            .setAttribute(THREAD_NAME, threadRoot.name)
            .setAttribute(SAMPLE_TYPE, threadRoot.sampleType)
            .setAttribute(VALUE, threadRoot.value)
            .setAttribute(INTERVAL_MS, intervalMs)
            .setAttribute(AGGREGATED, true)
            .setAttribute(SYNTHETIC_DURATION, true)
            .startSpan();
    tick();
    // End parents before emitting children: widths are known up front, and the
    // batch span processor queues spans in end order. Ending the root last let a
    // full queue drop it, orphaning the whole tree ("missing span" in the UI).
    root.end(startNanos + width(threadRoot.value), TimeUnit.NANOSECONDS);
    emitChildren(threadRoot, root, startNanos, threadRoot.value, budget);
  }

  private void emitChildren(Node node, Span parentSpan, long offsetNanos, long total, long[] budget) {
    long cursor = offsetNanos;
    Context parentCtx = Context.root().with(parentSpan);
    for (Node child : sorted(node)) {
      if (budget[0] <= 0) {
        return;
      }
      budget[0]--;
      Span span =
          tracer
              .spanBuilder(child.name)
              .setParent(parentCtx)
              .setSpanKind(SpanKind.INTERNAL)
              .setStartTimestamp(cursor, TimeUnit.NANOSECONDS)
              .setAttribute(CODE_FUNCTION, child.name)
              .setAttribute(FRAME, child.name)
              .setAttribute(CATEGORY, categoryName(child))
              .setAttribute(VALUE, child.value)
              .setAttribute(SELF, child.self)
              .setAttribute(TOTAL, total)
              .setAttribute(AGGREGATED, true)
              .setAttribute(SYNTHETIC_DURATION, true)
              .startSpan();
      long childStart = cursor;
      cursor += width(child.value);
      span.end(cursor, TimeUnit.NANOSECONDS);
      tick();
      emitChildren(child, span, childStart, total, budget);
    }
  }

  private static Node mergeAll(Map<String, Node> threadRoots) {
    Node all = new Node("all threads", null, "all");
    for (Map.Entry<String, Node> e : threadRoots.entrySet()) {
      all.children.put(e.getKey(), e.getValue());
      all.value += e.getValue().value;
    }
    return all;
  }

  private long width(long samples) {
    return TimeUnit.MILLISECONDS.toNanos(samples * samplingPeriodMs);
  }

  /** Whether the current flush is paced (false for the final shutdown drain). */
  private boolean paced = true;

  private void tick() {
    if (paced) {
      pacer.tick();
    }
  }

  private static List<Node> sorted(Node node) {
    List<Node> list = new ArrayList<>(node.children.values());
    list.sort((a, b) -> Long.compare(b.value, a.value));
    return list;
  }

  private static long toNanos(Instant i) {
    return TimeUnit.SECONDS.toNanos(i.getEpochSecond()) + i.getNano();
  }

  private static String categoryName(Node node) {
    return (node.category != null ? node.category : JfrFrames.Category.OTHER).name();
  }

  private String frameName(RecordedFrame frame) {
    return JfrFrames.name(frame, frameFormat);
  }

  private String threadName(RecordedEvent event) {
    RecordedThread thread = null;
    if (event.hasField("sampledThread")) {
      thread = event.getThread("sampledThread");
    }
    if (thread == null) {
      thread = event.getThread();
    }
    if (thread == null) {
      return "unknown";
    }
    String name = thread.getJavaName() != null ? thread.getJavaName() : thread.getOSName();
    if (name == null) {
      return "unknown";
    }
    return normalizer != null ? normalizer.normalize(name) : name;
  }

  private static final class Node {
    final String name;
    final Node parent;
    final String sampleType;
    final Map<String, Node> children = new HashMap<>();
    long value;
    long self;
    JfrFrames.Category category;

    Node(String name, Node parent, String sampleType) {
      this.name = name;
      this.parent = parent;
      this.sampleType = sampleType;
    }
  }
}
