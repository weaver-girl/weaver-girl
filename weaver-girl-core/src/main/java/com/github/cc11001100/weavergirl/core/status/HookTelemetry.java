package com.github.cc11001100.weavergirl.core.status;

import com.github.cc11001100.weavergirl.api.config.PerformanceSwitches;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;

/**
 * Process-wide switch and recorder for the per-hook telemetry the advices perform around every
 * callback: the two {@link System#nanoTime()} reads, the per-hook metrics recording and the
 * plugin-level metrics mirror.
 *
 * <p>Telemetry is observation only — it never changes whether a hook runs or what a hook does.
 * On a throughput-sensitive deployment that does not consume the agent's /stats or Prometheus
 * output, it is pure overhead on the hot path: measured on the reference machine, a single hook
 * spends roughly 20 ns in clock reads plus ~15 ns + ~9 ns in the two metric recorders, per
 * callback. This switch removes that whole block and keeps dispatch, the circuit-breaker check and
 * the hook invocation. Measured end to end in {@code InstrumentationOverheadBenchmark}, one hook
 * costs roughly a third as much with it off as with it on (see
 * {@code docs/benchmarks/baseline-v1.md}).
 *
 * <p>The circuit breaker's <em>failure</em> tripping is unaffected: a hook that throws is still
 * counted and still trips, because that path passes {@code -1} as the duration (unknown) and the
 * breaker only uses duration for slow-call detection.
 *
 * <p>The state lives in {@link PerformanceSwitches}, so this switch, the return-snapshot switch,
 * the MDC bridge, the plugin-metrics mirror and the circuit breaker can all be configured from
 * one place: {@code -Dweavergirl.telemetry.enabled=false}, the {@code telemetry=false} agent
 * argument, a YAML key, or {@link #setEnabled(boolean)} at runtime.
 *
 * <p>All advices (method, constructor, static-init, field, catch, argument-rewrite) record through
 * {@link #record(String, boolean, long)} so a deployment that switches telemetry off stops paying
 * for it everywhere, not just on the method path.
 *
 * @since 1.0.0
 */
public final class HookTelemetry {

  private HookTelemetry() {}

  /** @return whether the per-hook telemetry (timing and metrics) should be recorded */
  public static boolean isEnabled() {
    return PerformanceSwitches.isTelemetryEnabled();
  }

  /** Turn the telemetry on or off. */
  public static void setEnabled(boolean value) {
    PerformanceSwitches.setEnabled(PerformanceSwitches.TELEMETRY, value);
    // Start a fresh sampling window, so the first call after every enable/disable is timed. That
    // keeps the behaviour predictable for a caller that toggles telemetry and immediately measures,
    // and costs one thread-local removal at a config change, not per call.
    // The counter now lives in the advice's shared per-thread slot; reset it so the first call
    // after the toggle is timed (the advice treats counter 0 as "sample this one").
    com.github.cc11001100.weavergirl.core.InterceptorHolder.threadSlot()[1] = 0;
  }

  /**
   * How many calls skip the clock read and record only a count.
   *
   * <p>Timing every call means two {@code nanoTime()} reads (~20 ns each on the reference machine)
   * plus the metric bookkeeping, which made telemetry the single largest per-call cost (~119 ns)
   * while its consumers — latency percentiles, slow-call counts, per-hook rates — are statistical
   * by nature and do not need every invocation. One call in {@code TIMING_INTERVAL} is timed; the
   * rest are counted, so invocation counts stay exact and the latency distribution is sampled.
   *
   * <p>Set to 1 for exact timing ({@code -Dweavergirl.hook.timingInterval=1}), or 0 to time every
   * call again. Default 64 keeps the sampling noise on a percentile well below its own bucket
   * resolution while removing almost all of the clock cost.
   */
  private static final int TIMING_INTERVAL_DEFAULT = 64;

  /**
   * How many calls skip the clock read and record only a count.
   *
   * <p>Timing every call means two {@code nanoTime()} reads (~20 ns each on the reference machine)
   * plus the metric bookkeeping, which made telemetry the single largest per-call cost (~119 ns)
   * while its consumers — latency percentiles, slow-call counts, per-hook rates — are statistical
   * by nature and do not need every invocation. One call in {@code TIMING_INTERVAL} is timed; the
   * rest are counted, so invocation counts stay exact and the latency distribution is sampled.
   *
   * <p>Set to 1 for exact timing on every call ({@code -Dweavergirl.hook.timingInterval=1}).
   * Default 64 keeps the sampling error well below a bucket's own resolution while removing almost
   * all of the clock cost.
   */
  private static final int TIMING_INTERVAL =
      Math.max(1, Integer.getInteger("weavergirl.hook.timingInterval", TIMING_INTERVAL_DEFAULT));

  /**
   * Take the pre-callback timestamp, or {@code 0} when this call is not being timed.
   *
   * <p>Returns {@code 0} in three cases, all of which make {@link #record} skip the duration work:
   * telemetry is off, this call falls outside the sampling window, or the caller is on a thread
   * that cannot sample. The invocation itself is still counted by the advice.
   *
   * @return {@code nanoTime()} when this call should be timed, otherwise {@code 0}
   */
  public static long startNanos() {
    if (!isEnabled()) {
      return 0L;
    }
    // The sampling counter rides in the same per-thread array as the re-entrancy depth, so the
    // caller's own advice has already fetched it; the slot is read here only when telemetry is on.
    int[] slot = com.github.cc11001100.weavergirl.core.InterceptorHolder.threadSlot();
    // Index 1 is this sampler's counter; index 0 is the re-entrancy depth the advice is using in
    // the same array. The first call on a thread is always timed, so a caller asking once (a test,
    // a smoke check, the first request after startup) still gets a real duration.
    if (slot[1] != 0 && ++slot[1] % TIMING_INTERVAL != 0) {
      return 0L;
    }
    slot[1]++;
    return System.nanoTime();
  }

  /**
   * Record one hook callback's outcome and duration.
   *
   * <p>A zero {@code startNanos} means the clock was not read, because telemetry was off when the
   * callback began. Deciding on that value rather than on the current switch state matters: if the
   * switch flipped to on mid-callback, timing against 0 would produce an enormous duration and
   * spuriously trip the slow-call breaker.
   *
   * @param name the interceptor definition name
   * @param success whether the callback completed without throwing
   * @param startNanos the value {@link #startNanos()} returned before the callback
   */
  public static void record(String name, boolean success, long startNanos) {
    if (startNanos == 0L) {
      // Not timed (telemetry off, or this call fell outside the sampling window). A success in
      // this case is a single counter increment: an untimed success cannot trip the breaker (the
      // breaker only acts on failures and on explicit slow-call detection, neither of which a
      // success provides) and the plugin mirror only needs durations and error rates, which the
      // sampled path already supplies. Only a failure takes the full path, so a hook that throws
      // still counts and still trips its breaker.
      AgentStatus.getInstance().recordInterceptorInvocation(name, success, -1L);
      if (!success) {
        InterceptorHolder.recordOutcome(name, false, -1L);
      }
      return;
    }
    long hookNanos = System.nanoTime() - startNanos;
    if (hookNanos < 0) {
      hookNanos = 0;
    }
    InterceptorHolder.recordOutcome(name, success, hookNanos);
    AgentStatus.getInstance().recordInterceptorInvocation(name, success, hookNanos);
  }
}
