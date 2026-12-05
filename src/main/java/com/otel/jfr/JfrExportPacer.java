package com.otel.jfr;

/**
 * Spreads a burst of log records / spans over time so the SDK's batch
 * processors never overflow.
 *
 * <p>A flush emits a whole window at once (thousands of tree nodes), but the
 * agent's BatchLogRecordProcessor and BatchSpanProcessor queue at most 2048
 * items by default and drop the rest ("dropped N span(s) ... queue is full").
 * A dropped child node leaves a hole in the flame graph. Pacing to a rate the
 * exporter keeps up with avoids that; at the default 1000/s a 5000-node window
 * takes about five seconds to drain on the flush thread.
 */
final class JfrExportPacer {

  private static final long SLICE_MS = 250L;

  private final long perSlice;
  private long emittedInSlice = 0L;

  /** {@code maxPerSecond <= 0} disables pacing. */
  JfrExportPacer(long maxPerSecond) {
    this.perSlice = maxPerSecond > 0 ? Math.max(1L, maxPerSecond * SLICE_MS / 1000L) : 0L;
  }

  /** Call once per emitted item; sleeps when the current slice is used up. */
  void tick() {
    if (perSlice == 0L || ++emittedInSlice < perSlice) {
      return;
    }
    emittedInSlice = 0L;
    try {
      Thread.sleep(SLICE_MS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** Starts a fresh burst (the gap between flushes already drained the queue). */
  void reset() {
    emittedInSlice = 0L;
  }
}
