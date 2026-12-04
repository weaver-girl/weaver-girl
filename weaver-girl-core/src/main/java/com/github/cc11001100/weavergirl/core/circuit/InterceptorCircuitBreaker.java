package com.github.cc11001100.weavergirl.core.circuit;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Circuit breaker for interceptor callbacks. If an interceptor fails N consecutive times, it is
 * disabled for a cooldown period. This prevents a broken interceptor from degrading the entire
 * application.
 *
 * <p>States:
 *
 * <ul>
 *   <li>CLOSED — interceptor is active, failures are counted
 *   <li>OPEN — interceptor is disabled, calls are skipped
 * </ul>
 *
 * <p>After cooldown expires, the circuit transitions back to CLOSED and gives the interceptor
 * another chance.
 *
 * <p>Thread safety: State transitions are guarded by per-interceptor synchronization to prevent
 * race conditions between shouldInvoke() and recordFailure().
 */
public class InterceptorCircuitBreaker {

  private static final Logger log = LoggerFactory.getLogger(InterceptorCircuitBreaker.class);

  /**
   * Consecutive failures that trip the breaker. Volatile so an operator can retune it at runtime
   * from agent arguments; the value is read on every recorded outcome.
   */
  private volatile int failureThreshold;

  /** OPEN-state cooldown before a half-open retry. Volatile for the same reason. */
  private volatile long cooldownMillis;

  /**
   * A single interceptor callback whose duration exceeds this is a "slow call". When {@code
   * slowConsecutiveLimit} slow calls happen in a row, the breaker trips OPEN (auto-degradation),
   * protecting the host from a hook that does not throw but is too expensive to run on every
   * invocation. Defaults to the same threshold the per-hook metrics use ({@code
   * -Dweavergirl.hook.slowThresholdNanos}, 50ms) so "slow" means the same thing for reporting and
   * tripping. {@code <= 0} disables slow-call tripping.
   */
  private final long slowThresholdNanos;

  private final int slowConsecutiveLimit;

  private final ConcurrentHashMap<String, State> states = new ConcurrentHashMap<>();

  public InterceptorCircuitBreaker() {
    this(5, 60_000); // 5 failures, 60 second cooldown
  }

  public InterceptorCircuitBreaker(int failureThreshold, long cooldownMillis) {
    this(
        failureThreshold,
        cooldownMillis,
        Long.getLong("weavergirl.hook.slowThresholdNanos", 50_000_000L),
        10);
  }

  /**
   * @param failureThreshold consecutive failures that trip the breaker
   * @param cooldownMillis OPEN-state cooldown before a half-open retry
   * @param slowThresholdNanos per-call duration that counts as a slow call ({@code <=0} disables)
   * @param slowConsecutiveLimit consecutive slow calls that trip the breaker
   */
  public InterceptorCircuitBreaker(
      int failureThreshold,
      long cooldownMillis,
      long slowThresholdNanos,
      int slowConsecutiveLimit) {
    this.failureThreshold = failureThreshold;
    this.cooldownMillis = cooldownMillis;
    this.slowThresholdNanos = slowThresholdNanos;
    this.slowConsecutiveLimit = slowConsecutiveLimit;
  }

  /**
   * Retune the breaker from agent configuration.
   *
   * <p>Called once at bootstrap and again when the dynamic config changes the same keys, so the
   * documented {@code circuitBreakerThreshold} / {@code circuitBreakerCooldownMs} arguments do what
   * they say instead of only being logged. Non-positive values are ignored: a zero threshold would
   * trip on the first success.
   *
   * @param failureThreshold consecutive failures that trip the breaker, or {@code <= 0} to keep the
   *     current value
   * @param cooldownMillis cooldown before a retry, or {@code <= 0} to keep the current value
   */
  public void configure(int failureThreshold, long cooldownMillis) {
    if (failureThreshold > 0) {
      this.failureThreshold = failureThreshold;
    }
    if (cooldownMillis > 0) {
      this.cooldownMillis = cooldownMillis;
    }
  }

  /** @return the threshold currently in effect, for diagnostics. */
  public int getFailureThreshold() {
    return failureThreshold;
  }

  /** @return the cooldown currently in effect, for diagnostics. */
  public long getCooldownMillis() {
    return cooldownMillis;
  }

  /**
   * Drop every per-interceptor state and return to the constructor defaults. For test cleanup
   * only: a test that trips a hook leaves that hook OPEN for its cooldown, so a later test that
   * happens to use the same interceptor name starts disabled — the same class of order-dependent
   * failure as the sampling and kill-switch leaks.
   */
  public void resetForTest() {
    states.clear();
    failureThreshold = 5;
    cooldownMillis = 60_000L;
  }

  /** Check if the interceptor with the given name should be invoked. */
  public boolean shouldInvoke(String interceptorName) {
    // No interceptor has ever recorded an outcome on this breaker: nothing can be open, so skip
    // the map lookup entirely. This is the state of every breaker until a hook first completes, and
    // on a fresh JVM/restart it is the state of the whole hot path. The check is one volatile read.
    if (states.isEmpty()) {
      return true;
    }
    State state = states.get(interceptorName);
    if (state == null) {
      return true; // no state = never failed = allow
    }
    // The healthy path must not take a monitor: this runs on every hook invocation, and
    // synchronized(state) was the single largest frame in a profile of a matched call. `open` is
    // volatile, so the common "closed" answer is one volatile read. Only a tripped breaker enters
    // the lock, where the cooldown is checked and possibly reset — a rare transition.
    if (!state.open) {
      return true;
    }
    synchronized (state) {
      if (!state.open) {
        // Another thread already reset it while we were waiting.
        return true;
      }
      if (System.currentTimeMillis() - state.openedAt > cooldownMillis) {
        // Half-open: give it another chance
        state.open = false;
        state.failures.set(0);
        log.info("Circuit breaker for '{}' reset after cooldown", interceptorName);
        return true;
      }
      return false; // still in cooldown
    }
  }

  /** Record a successful invocation. */
  public void recordSuccess(String interceptorName) {
    State state = states.get(interceptorName);
    if (state != null) {
      synchronized (state) {
        state.failures.set(0);
      }
    }
  }

  /** Record a failed invocation. */
  public void recordFailure(String interceptorName) {
    State state = states.computeIfAbsent(interceptorName, k -> new State());
    synchronized (state) {
      int failures = state.failures.incrementAndGet();
      if (failures >= failureThreshold && !state.open) {
        trip(state, interceptorName, failures + " failures");
      }
    }
  }

  /**
   * Record the outcome of an invocation in a single call, driving both the failure-count and
   * slow-call (auto-degradation) logic. This is the entry point used by the inlined
   * {@code @Advice}: it measures the hook's duration and passes it here so a hook that is
   * consistently too slow — but never throws — is still tripped. A non-slow call resets the
   * consecutive-slow counter; a slow call increments it and trips OPEN at the limit. Success resets
   * the failure counter, mirroring {@link #recordSuccess(String)}.
   */
  public void recordOutcome(String interceptorName, boolean success, long durationNanos) {
    // Fast path: a successful, fast call cannot trip anything. The only work it needs is clearing
    // counters a previous failure/slow call may have raised, and that needs no lock. Healthy
    // hooks — the overwhelming majority — therefore never create a state entry or synchronize.
    boolean slow = slowThresholdNanos > 0 && durationNanos >= slowThresholdNanos;
    State state = states.get(interceptorName);
    if (state == null) {
      // Keep the entry even for a healthy hook: snapshot() reports every hook that has run.
      state = states.computeIfAbsent(interceptorName, k -> new State());
    }
    if (success && !slow) {
      if (state.failures.get() != 0) {
        state.failures.set(0);
      }
      if (state.consecutiveSlow.get() != 0) {
        state.consecutiveSlow.set(0);
      }
      return;
    }
    synchronized (state) {
      if (success) {
        state.failures.set(0);
      } else {
        int failures = state.failures.incrementAndGet();
        if (failures >= failureThreshold && !state.open) {
          trip(state, interceptorName, failures + " failures");
        }
      }
      if (slowThresholdNanos > 0) {
        if (durationNanos >= slowThresholdNanos) {
          int slowCount = state.consecutiveSlow.incrementAndGet();
          if (slowCount >= slowConsecutiveLimit && !state.open) {
            trip(
                state,
                interceptorName,
                slowCount + " consecutive slow calls (>= " + (slowThresholdNanos / 1_000_000) + "ms)");
          }
        } else {
          state.consecutiveSlow.set(0);
        }
      }
    }
  }

  /**
   * Flip a state to OPEN and record the trip. Centralised so every trip path (failure-count and
   * slow-call) is logged identically and increments the per-hook {@code timesTripped} counter that
   * {@link #snapshot()} exposes.
   */
  private void trip(State state, String interceptorName, String reason) {
    state.open = true;
    state.openedAt = System.currentTimeMillis();
    state.timesTripped.incrementAndGet();
    log.warn(
        "Circuit breaker OPEN for interceptor '{}' after {} (cooldown: {}ms)",
        interceptorName,
        reason,
        cooldownMillis);
  }

  /**
   * Read-only snapshot of every interceptor's breaker state for observability (exposed via the
   * agent's /stats endpoint). Safe to call infrequently from a management thread; each entry is
   * read under the per-interceptor lock.
   */
  public List<BreakerSnapshot> snapshot() {
    List<BreakerSnapshot> list = new ArrayList<>(states.size());
    states.forEach(
        (name, state) -> {
          synchronized (state) {
            list.add(
                new BreakerSnapshot(
                    name,
                    state.open,
                    state.failures.get(),
                    state.consecutiveSlow.get(),
                    state.timesTripped.get()));
          }
        });
    return list;
  }

  /** Immutable view of one interceptor's circuit-breaker state at a point in time. */
  public static final class BreakerSnapshot
      implements com.github.cc11001100.weavergirl.api.circuit.CircuitBreakerView {
    private final String name;
    private final boolean open;
    private final int consecutiveFailures;
    private final int consecutiveSlow;
    private final long timesTripped;

    BreakerSnapshot(
        String name,
        boolean open,
        int consecutiveFailures,
        int consecutiveSlow,
        long timesTripped) {
      this.name = name;
      this.open = open;
      this.consecutiveFailures = consecutiveFailures;
      this.consecutiveSlow = consecutiveSlow;
      this.timesTripped = timesTripped;
    }

    public String getName() {
      return name;
    }

    @Override
    public String getInterceptorName() {
      return name;
    }

    @Override
    public boolean isOpen() {
      return open;
    }

    @Override
    public int getConsecutiveFailures() {
      return consecutiveFailures;
    }

    @Override
    public int getConsecutiveSlow() {
      return consecutiveSlow;
    }

    @Override
    public long getTimesTripped() {
      return timesTripped;
    }
  }

  private static class State {
    final AtomicInteger failures = new AtomicInteger(0);
    final AtomicInteger consecutiveSlow = new AtomicInteger(0);
    final AtomicLong timesTripped = new AtomicLong(0);
    volatile boolean open = false;
    volatile long openedAt = 0;
  }
}
