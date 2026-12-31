package com.github.cc11001100.weavergirl.core.alert;

import com.github.cc11001100.weavergirl.api.alert.AlertEngine;
import com.github.cc11001100.weavergirl.api.alert.AlertRule;
import com.github.cc11001100.weavergirl.api.circuit.CircuitBreakerRegistry;
import com.github.cc11001100.weavergirl.api.circuit.CircuitBreakerView;
import com.github.cc11001100.weavergirl.core.status.AgentStatus;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Feeds the engine's own gauges to the configured alert rules on a timer.
 *
 * <p>{@code alertRules} became readable in T6, but a rule only fires when someone calls {@link
 * AlertEngine#evaluate(String, double)}. This class is that caller: every interval it measures the
 * window's deltas on {@link AgentStatus} and the current breaker states, then evaluates the rules
 * that ask for those metrics.
 *
 * <p>Metric names a rule can name, and what the value is:
 *
 * <table>
 *   <caption>metrics</caption>
 *   <tr><th>metric</th><th>value</th><th>skipped when</th></tr>
 *   <tr><td>{@code error_rate}</td><td>errors / invocations in the window, 0..1</td><td>no
 *       invocation in the window</td></tr>
 *   <tr><td>{@code duration_ms}</td><td>the slowest callback in the window, milliseconds</td>
 *       <td>no slow call in the window</td></tr>
 *   <tr><td>{@code circuit_state}</td><td>how many breakers are currently OPEN</td><td>never</td>
 *       </tr>
 * </table>
 *
 * <p>A condition that stays true would otherwise fire on every tick and flood the history and any
 * webhook, so each metric re-alerts at most once per {@code alertRefireSeconds} (default 300).
 *
 * <p>The timer is a daemon thread started only when at least one rule is configured; an agent with
 * no {@code alertRules} pays nothing for this class. Like {@link
 * com.github.cc11001100.weavergirl.core.sampling.SamplingMonitor} it keeps every running instance
 * in a static set with {@link #stopAllForTest()}, because a monitor left running adapts shared
 * process state for the rest of the JVM and leaks into other tests.
 */
public class AlertRuleEvaluator {

  private static final Logger log = LoggerFactory.getLogger(AlertRuleEvaluator.class);

  /** Metric names the built-in gauges answer. */
  public static final String METRIC_ERROR_RATE = "error_rate";

  public static final String METRIC_DURATION_MS = "duration_ms";
  public static final String METRIC_CIRCUIT_STATE = "circuit_state";

  /** Every evaluator still running, for test cleanup. */
  private static final Set<AlertRuleEvaluator> RUNNING =
      Collections.newSetFromMap(new ConcurrentHashMap<AlertRuleEvaluator, Boolean>());

  private final AtomicBoolean running = new AtomicBoolean(false);
  private final Map<String, Long> lastAlertedMs = new ConcurrentHashMap<>();
  private ScheduledExecutorService scheduler;
  private long intervalSeconds = 30;
  private long refireSeconds = 300;
  private long lastInvocations;
  private long lastErrors;
  /** Per-hook {@code slowCalls} count at the previous pass, keyed by hook name. */
  private final Map<String, Long> lastSlowCalls = new ConcurrentHashMap<>();

  /** Start the timer. Every call after the first is a no-op. */
  public void start() {
    if (!running.compareAndSet(false, true)) {
      return;
    }
    RUNNING.add(this);
    lastInvocations = AgentStatus.getInstance().getInterceptorInvocationCount();
    lastErrors = AgentStatus.getInstance().getInterceptorErrorCount();
    for (Map.Entry<String, AgentStatus.InterceptorMetrics> entry :
        AgentStatus.getInstance().getInterceptorMetrics().entrySet()) {
      lastSlowCalls.put(entry.getKey(), entry.getValue().getSlowCalls());
    }
    scheduler =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread thread = new Thread(r, "weaver-girl-alert-evaluator");
              thread.setDaemon(true);
              return thread;
            });
    scheduler.scheduleAtFixedRate(
        this::check, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
    log.info(
        "Alert evaluator started (interval {}s, refire {}s)", intervalSeconds, refireSeconds);
  }

  /** Stop the timer. Every call after the first is a no-op. */
  public void stop() {
    if (running.compareAndSet(true, false)) {
      RUNNING.remove(this);
      if (scheduler != null) {
        scheduler.shutdown();
        scheduler = null;
      }
      log.info("Alert evaluator stopped");
    }
  }

  /** Stop every evaluator still running. For test cleanup only. */
  public static void stopAllForTest() {
    for (AlertRuleEvaluator evaluator : RUNNING) {
      evaluator.stop();
    }
    RUNNING.clear();
  }

  /** How many evaluators are running, for tests and the gate. */
  public static int runningCount() {
    return RUNNING.size();
  }

  public boolean isRunning() {
    return running.get();
  }

  public void setIntervalSeconds(long seconds) {
    this.intervalSeconds = seconds < 1 ? 1 : seconds;
  }

  public void setRefireSeconds(long seconds) {
    this.refireSeconds = seconds < 0 ? 0 : seconds;
  }

  /**
   * One evaluation pass. Public so a test can drive it without waiting for the timer.
   *
   * <p>Exceptions are logged, never thrown: a failed pass must not kill the scheduler, which would
   * silence the alerts for the rest of the process.
   */
  public void check() {
    try {
      evaluate(METRIC_ERROR_RATE, windowErrorRate());
      evaluate(METRIC_DURATION_MS, windowSlowestMillis());
      evaluate(METRIC_CIRCUIT_STATE, (double) openBreakers());
    } catch (Throwable failed) {
      log.warn("Alert evaluator pass failed: {}", failed.getMessage());
    }
  }

  /**
   * Evaluate a measured value against the rules that ask for this metric.
   *
   * @param metric the metric name
   * @param value the measured value, or {@code null} when the window has nothing to say (then no
   *     rule is evaluated, so a silent window cannot look like a satisfied rule)
   */
  private void evaluate(String metric, Double value) {
    if (value == null) {
      return;
    }
    List<AlertRule> interested = new ArrayList<>();
    for (AlertRule rule : AlertEngine.getRules()) {
      if (rule.isEnabled() && metric.equals(rule.getMetric())) {
        interested.add(rule);
      }
    }
    if (interested.isEmpty()) {
      return;
    }
    // Any of the rules would fire? Evaluate the metric only when at least one of them currently
    // does, so a below-threshold window cannot re-arm the refire window / history.
    boolean anyFires = false;
    for (AlertRule rule : interested) {
      if (rule.evaluate(value.doubleValue())) {
        anyFires = true;
        break;
      }
    }
    if (!anyFires || !refireAllows(metric)) {
      return;
    }
    AlertEngine.evaluate(metric, value.doubleValue());
  }

  private boolean refireAllows(String metric) {
    long now = System.currentTimeMillis();
    Long previous = lastAlertedMs.get(metric);
    if (previous != null && now - previous < refireSeconds * 1000L) {
      return false;
    }
    lastAlertedMs.put(metric, now);
    return true;
  }

  /**
   * Errors over invocations in the window, or null when nothing ran.
   *
   * <p>The sum comes from the per-hook {@link AgentStatus.InterceptorMetrics}, not from the two
   * global counters: those are bumped at different points on the advice path (the invocation count
   * by the dispatcher, the error count again by {@code recordInterceptorInvocation}), so a ratio
   * read from them can exceed 1. The per-hook pair is updated together, by the same call.
   */
  private Double windowErrorRate() {
    long invocations = 0;
    long errors = 0;
    for (AgentStatus.InterceptorMetrics metrics :
        AgentStatus.getInstance().getInterceptorMetrics().values()) {
      invocations += metrics.getInvocations();
      errors += metrics.getErrors();
    }
    long invocationsDelta = invocations - lastInvocations;
    long errorsDelta = errors - lastErrors;
    lastInvocations = invocations;
    lastErrors = errors;
    if (invocationsDelta <= 0) {
      return null;
    }
    return (double) errorsDelta / (double) invocationsDelta;
  }

  /**
   * The slowest callback this window, in ms, or null when no callback was slow.
   *
   * <p>{@code maxNanos} is a lifetime high-water mark, not a per-window one, so it is only read
   * when this window recorded a new slow call: the {@code slowCalls} delta says so, and the
   * histogram is not otherwise needed. A window with calls but no slow ones is undefined (null),
   * so a duration rule cannot fire for traffic that was all fast.
   */
  private Double windowSlowestMillis() {
    double slowestMillis = -1.0;
    for (Map.Entry<String, AgentStatus.InterceptorMetrics> entry :
        AgentStatus.getInstance().getInterceptorMetrics().entrySet()) {
      long slowCalls = entry.getValue().getSlowCalls();
      Long previous = lastSlowCalls.get(entry.getKey());
      long slowDelta = slowCalls - (previous == null ? 0L : previous);
      lastSlowCalls.put(entry.getKey(), slowCalls);
      if (slowDelta > 0) {
        // maxNanos was recorded at the top of that slow call and only a fast call in between
        // lowers the lifetime mark; a window that saw any slow call is over the threshold, and the
        // lifetime max is the best available upper bound for it.
        slowestMillis = Math.max(slowestMillis, entry.getValue().getMaxNanos() / 1_000_000.0);
      }
    }
    // Forget hooks that no longer exist, so the map does not grow with every class unloaded.
    if (lastSlowCalls.size() > AgentStatus.getInstance().getInterceptorMetrics().size() * 2 + 8) {
      lastSlowCalls.keySet().retainAll(AgentStatus.getInstance().getInterceptorMetrics().keySet());
    }
    return slowestMillis < 0 ? null : slowestMillis;
  }

  /** How many circuit breakers are OPEN right now. */
  private int openBreakers() {
    int open = 0;
    for (CircuitBreakerView view : CircuitBreakerRegistry.snapshots()) {
      if (view != null && view.isOpen()) {
        open++;
      }
    }
    return open;
  }
}
