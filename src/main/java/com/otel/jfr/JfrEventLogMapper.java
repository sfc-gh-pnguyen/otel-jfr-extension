package com.otel.jfr;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.logs.LogRecordBuilder;
import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.logs.Severity;
import java.util.List;
import jdk.jfr.consumer.RecordedClass;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordedThread;

/**
 * Emits individual slow JFR events as log records, for the detail the metrics
 * cannot carry without unbounded cardinality:
 *
 * <ul>
 *   <li>{@code jfr.jvm.jit.compilation}: one record per JIT compilation at or
 *       above {@code jit-threshold-ms}, with the compiled method;
 *   <li>{@code jfr.jvm.monitor.wait} / {@code jfr.jvm.monitor.enter}: one record
 *       per monitor wait or contended monitor enter at or above {@code
 *       lock-event-threshold-ms}, with the waiting thread's stack trace (where
 *       the thread waited, and on which lock class).
 * </ul>
 *
 * <p>Monitor records are capped at {@code lock-event-max-per-second}; events
 * over the cap still reach the duration histograms, only the record is skipped.
 */
final class JfrEventLogMapper {

  private static final java.util.logging.Logger LOG =
      java.util.logging.Logger.getLogger(JfrEventLogMapper.class.getName());

  private static final AttributeKey<String> EVENT_NAME = AttributeKey.stringKey("event.name");
  private static final AttributeKey<String> THREAD_NAME = AttributeKey.stringKey("jfr.thread.name");
  private static final AttributeKey<Double> DURATION_S = AttributeKey.doubleKey("jfr.duration.s");
  private static final AttributeKey<String> JIT_METHOD = AttributeKey.stringKey("jvm.jit.method");
  private static final AttributeKey<String> JIT_COMPILER = AttributeKey.stringKey("jvm.jit.compiler");
  private static final AttributeKey<Long> JIT_LEVEL = AttributeKey.longKey("jvm.jit.compile_level");
  private static final AttributeKey<Boolean> JIT_SUCCEEDED =
      AttributeKey.booleanKey("jvm.jit.succeeded");
  private static final AttributeKey<Boolean> JIT_OSR = AttributeKey.booleanKey("jvm.jit.osr");
  private static final AttributeKey<Long> JIT_CODE_SIZE = AttributeKey.longKey("jvm.jit.code_size");
  private static final AttributeKey<String> MONITOR_CLASS =
      AttributeKey.stringKey("jvm.jfr.monitor.class");
  private static final AttributeKey<Boolean> MONITOR_TIMED_OUT =
      AttributeKey.booleanKey("jvm.jfr.monitor.timed_out");
  private static final AttributeKey<String> STACK_TOP = AttributeKey.stringKey("jfr.stack.top");
  private static final AttributeKey<Long> STACK_DEPTH = AttributeKey.longKey("jfr.stack.depth");

  private static final int MAX_STACK_LINES = 64;

  private final Logger logger;
  private final ThreadNameNormalizer normalizer;
  private final long lockEventThresholdNanos;
  private final long lockEventMaxPerSecond;

  private final Object budgetLock = new Object();
  private long budgetWindowStartMs = 0L;
  private long lockEventsInWindow = 0L;

  JfrEventLogMapper(
      OpenTelemetry openTelemetry,
      boolean normalizeThreadNames,
      long lockEventThresholdMs,
      long lockEventMaxPerSecond) {
    Logger lg = null;
    try {
      lg = openTelemetry.getLogsBridge().get("com.otel.jfr");
    } catch (RuntimeException | LinkageError t) {
      LOG.log(
          java.util.logging.Level.WARNING,
          "otel-jfr-extension: logs bridge unavailable; JIT and monitor event logs disabled",
          t);
    }
    this.logger = lg;
    this.normalizer = normalizeThreadNames ? new ThreadNameNormalizer() : null;
    this.lockEventThresholdNanos = Math.max(0L, lockEventThresholdMs) * 1_000_000L;
    this.lockEventMaxPerSecond = lockEventMaxPerSecond;
  }

  // ---- jdk.Compilation (already thresholded by the recording) ----
  void onCompilation(RecordedEvent event) {
    if (logger == null) {
      return;
    }
    RecordedMethod method = event.hasField("method") ? (RecordedMethod) event.getValue("method") : null;
    String name =
        method != null
            ? JfrFrames.className(method) + "." + JfrFrames.methodName(method) + JfrFrames.descriptor(method)
            : "unknown";
    boolean succeeded = true;
    if (event.hasField("succeded")) {
      succeeded = event.getBoolean("succeded");
    } else if (event.hasField("succeeded")) {
      succeeded = event.getBoolean("succeeded");
    }
    LogRecordBuilder rec =
        logger
            .logRecordBuilder()
            .setTimestamp(event.getStartTime())
            .setSeverity(Severity.INFO)
            .setBody("JIT compilation " + name + " took " + millis(event) + " ms")
            .setAttribute(EVENT_NAME, "jfr.jvm.jit.compilation")
            .setAttribute(JIT_METHOD, name)
            .setAttribute(DURATION_S, seconds(event))
            .setAttribute(JIT_SUCCEEDED, succeeded)
            .setAttribute(THREAD_NAME, threadName(event.getThread()));
    if (event.hasField("compiler")) {
      String compiler = event.getString("compiler");
      rec.setAttribute(JIT_COMPILER, compiler != null ? compiler : "unknown");
    }
    if (event.hasField("compileLevel")) {
      rec.setAttribute(JIT_LEVEL, (long) event.getShort("compileLevel"));
    }
    if (event.hasField("isOsr")) {
      rec.setAttribute(JIT_OSR, event.getBoolean("isOsr"));
    }
    if (event.hasField("codeSize")) {
      rec.setAttribute(JIT_CODE_SIZE, event.getLong("codeSize"));
    }
    rec.emit();
  }

  // ---- jdk.JavaMonitorWait ----
  void onMonitorWait(RecordedEvent event) {
    if (!admitLockEvent(event)) {
      return;
    }
    boolean timedOut = event.hasField("timedOut") && event.getBoolean("timedOut");
    emitLockEvent(event, "jfr.jvm.monitor.wait", "waited")
        .setAttribute(MONITOR_TIMED_OUT, timedOut)
        .emit();
  }

  // ---- jdk.JavaMonitorEnter ----
  void onMonitorEnter(RecordedEvent event) {
    if (!admitLockEvent(event)) {
      return;
    }
    emitLockEvent(event, "jfr.jvm.monitor.enter", "blocked entering").emit();
  }

  private LogRecordBuilder emitLockEvent(RecordedEvent event, String eventName, String verb) {
    String monitorClass = className(event, "monitorClass");
    String thread = threadName(event.getThread());
    RecordedStackTrace st = event.getStackTrace();
    List<RecordedFrame> frames = st != null ? st.getFrames() : java.util.Collections.emptyList();
    StringBuilder body =
        new StringBuilder(256)
            .append(thread)
            .append(' ')
            .append(verb)
            .append(' ')
            .append(millis(event))
            .append(" ms on ")
            .append(monitorClass);
    int n = Math.min(frames.size(), MAX_STACK_LINES);
    for (int i = 0; i < n; i++) {
      body.append("\n\tat ").append(JfrFrames.name(frames.get(i), JfrFrames.Format.LINE));
    }
    LogRecordBuilder rec =
        logger
            .logRecordBuilder()
            .setTimestamp(event.getStartTime())
            .setSeverity(Severity.INFO)
            .setBody(body.toString())
            .setAttribute(EVENT_NAME, eventName)
            .setAttribute(THREAD_NAME, thread)
            .setAttribute(MONITOR_CLASS, monitorClass)
            .setAttribute(DURATION_S, seconds(event))
            .setAttribute(STACK_DEPTH, (long) frames.size());
    if (!frames.isEmpty()) {
      rec.setAttribute(STACK_TOP, JfrFrames.name(frames.get(0), JfrFrames.Format.LINE));
    }
    return rec;
  }

  /** Threshold and per-second cap for monitor records. */
  private boolean admitLockEvent(RecordedEvent event) {
    if (logger == null || event.getDuration().toNanos() < lockEventThresholdNanos) {
      return false;
    }
    if (lockEventMaxPerSecond <= 0) {
      return true;
    }
    synchronized (budgetLock) {
      long now = System.currentTimeMillis();
      if (now - budgetWindowStartMs >= 1000L) {
        budgetWindowStartMs = now;
        lockEventsInWindow = 0L;
      }
      return ++lockEventsInWindow <= lockEventMaxPerSecond;
    }
  }

  private static double seconds(RecordedEvent event) {
    return event.getDuration().toNanos() / 1_000_000_000.0;
  }

  private static long millis(RecordedEvent event) {
    return event.getDuration().toMillis();
  }

  private String threadName(RecordedThread thread) {
    if (thread == null) {
      return "unknown";
    }
    String name = thread.getJavaName() != null ? thread.getJavaName() : thread.getOSName();
    if (name == null) {
      return "unknown";
    }
    return normalizer != null ? normalizer.normalize(name) : name;
  }

  private static String className(RecordedEvent event, String field) {
    if (event.hasField(field)) {
      RecordedClass c = event.getClass(field);
      if (c != null && c.getName() != null) {
        return c.getName();
      }
    }
    return "unknown";
  }
}
