package com.github.cc11001100.weavergirl.core.alert;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.alert.AlertChannel;
import com.github.cc11001100.weavergirl.api.alert.AlertEngine;
import com.github.cc11001100.weavergirl.api.alert.AlertEvent;
import com.github.cc11001100.weavergirl.api.alert.AlertRule;
import com.github.cc11001100.weavergirl.api.circuit.CircuitBreakerRegistry;
import com.github.cc11001100.weavergirl.api.circuit.CircuitBreakerView;
import com.github.cc11001100.weavergirl.core.status.AgentStatus;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The evaluator is what actually calls {@code AlertEngine.evaluate}: without it a configured rule
 * never fires, which is exactly the dead-key defect T6 fixed. These tests pin the three metrics,
 * the window semantics (a silent window evaluates nothing), the refire window (a condition that
 * stays true must not flood the history) and the lifecycle (a stopped evaluator leaves no thread).
 */
class AlertRuleEvaluatorTest {

  private AlertRuleEvaluator evaluator;
  private final AtomicInteger channelCalls = new AtomicInteger(0);
  private final List<AlertEvent> received = Collections.synchronizedList(new ArrayList<>());

  @BeforeEach
  void fresh() {
    AlertEngine.clear();
    AgentStatus.getInstance().reset();
    CircuitBreakerRegistry.setProvider(null);
    channelCalls.set(0);
    received.clear();
    evaluator = new AlertRuleEvaluator();
    // The refire window must not interfere with a single pass in a test.
    evaluator.setRefireSeconds(0);
  }

  @AfterEach
  void cleanup() {
    if (evaluator != null) {
      evaluator.stop();
    }
    AlertRuleEvaluator.stopAllForTest();
    AlertEngine.clear();
    CircuitBreakerRegistry.setProvider(null);
    AgentStatus.getInstance().reset();
  }

  private AlertRule rule(String name, String metric, String operator, double threshold) {
    return AlertRule.builder()
        .name(name)
        .metric(metric)
        .operator(operator)
        .threshold(threshold)
        .build();
  }

  @Test
  void errorRateAboveThresholdFiresAndReachesAChannel() {
    AlertChannel recording =
        alert -> {
          channelCalls.incrementAndGet();
          received.add(alert);
        };
    AlertEngine.addRule(rule("high-error-rate", AlertRuleEvaluator.METRIC_ERROR_RATE, "gt", 0.5));
    AlertEngine.addChannel(recording);

    // Window: 4 calls, 3 failures -> 0.75. The first pass records the baseline.
    evaluator.check();
    for (int i = 0; i < 4; i++) {
      // Only the first succeeds: 3 errors out of 4 calls is 0.75, over the 0.5 threshold.
      AgentStatus.getInstance().recordInterceptorInvocation("hook-a", i < 1, 1_000_000L);
    }
    evaluator.check();

    assertEquals(1, channelCalls.get(), "the channel must receive the fired alert");
    assertEquals("high-error-rate", AlertEngine.getHistory().get(0).getRuleName());
    assertEquals(0.75, received.get(0).getActualValue(), 0.001);
  }

  @Test
  void anErrorRateBelowThresholdFiresNothing() {
    AlertEngine.addRule(rule("error-rate", AlertRuleEvaluator.METRIC_ERROR_RATE, "gt", 0.5));
    evaluator.check();
    for (int i = 0; i < 4; i++) {
      // 1 failure out of 4 calls is 0.25, under the 0.5 threshold.
      AgentStatus.getInstance().recordInterceptorInvocation("hook-a", i >= 1, 1_000_000L);
    }
    evaluator.check();

    assertTrue(AlertEngine.getHistory().isEmpty(), "0.25 is under 0.5; nothing may fire");
  }

  @Test
  void aSilentWindowEvaluatesNothing() {
    AlertEngine.addRule(rule("error-rate", AlertRuleEvaluator.METRIC_ERROR_RATE, "gt", 0.0));
    // Two passes with no invocations at all: rate is NaN/undefined, so a rule with threshold 0
    // must NOT fire on an empty window (a `gt 0` would otherwise alert for a quiet process).
    evaluator.check();
    evaluator.check();

    assertTrue(AlertEngine.getHistory().isEmpty(), "an empty window must not look like a violation");
  }

  @Test
  void slowestCallInTheWindowFiresTheDurationRule() {
    AlertEngine.addRule(rule("slow-call", AlertRuleEvaluator.METRIC_DURATION_MS, "gt", 50));
    evaluator.check();
    // 120 ms is a slow call (the engine's threshold is 50 ms); note the documented ABI: fail.
    AgentStatus.getInstance().recordInterceptorInvocation("hook-a", false, 120_000_000L);
    evaluator.check();

    assertEquals(1, AlertEngine.getHistory().size());
    assertEquals(120.0, AlertEngine.getHistory().get(0).getActualValue(), 0.001);
    assertEquals("slow-call", AlertEngine.getHistory().get(0).getRuleName());
  }

  @Test
  void aWindowWithoutANewSlowCallDoesNotRefire() {
    AlertEngine.addRule(rule("slow-call", AlertRuleEvaluator.METRIC_DURATION_MS, "gt", 50));
    evaluator.check(); // baseline
    AgentStatus.getInstance().recordInterceptorInvocation("hook-a", true, 120_000_000L);
    evaluator.check();
    assertEquals(1, AlertEngine.getHistory().size(), "the slow call fires once");

    // A quiet window carries no new slow call, so the metric is undefined and nothing is evaluated.
    evaluator.check();
    assertEquals(1, AlertEngine.getHistory().size(), "a quiet window must not re-alert");
  }

  @Test
  void openCircuitBreakersFireTheCircuitRule() {
    AlertEngine.addRule(rule("breaker-open", AlertRuleEvaluator.METRIC_CIRCUIT_STATE, "gt", 0));
    CircuitBreakerRegistry.setProvider(() -> openBreaker("hook-a"));
    evaluator.check();

    assertEquals(1, AlertEngine.getHistory().size());
    assertEquals(1.0, AlertEngine.getHistory().get(0).getActualValue(), 0.001);
    assertEquals("breaker-open", AlertEngine.getHistory().get(0).getRuleName());
  }

  @Test
  void aClosedBreakerFiresNothing() {
    AlertEngine.addRule(rule("breaker-open", AlertRuleEvaluator.METRIC_CIRCUIT_STATE, "gt", 0));
    CircuitBreakerRegistry.setProvider(() -> Collections.<CircuitBreakerView>singletonList(closed()));
    evaluator.check();

    assertTrue(AlertEngine.getHistory().isEmpty());
  }

  /** A condition that stays true re-alerts at most once per refire window. */
  @Test
  void aConditionThatStaysTrueReAlertsOnlyAfterTheRefireWindow() {
    AlertEngine.addRule(rule("breaker-open", AlertRuleEvaluator.METRIC_CIRCUIT_STATE, "gt", 0));
    evaluator.setRefireSeconds(300);
    CircuitBreakerRegistry.setProvider(() -> openBreaker("hook-a"));
    evaluator.check();
    evaluator.check();
    evaluator.check();

    assertEquals(1, AlertEngine.getHistory().size(), "three passes must produce one alert");

    // A window of zero disables the suppression: the next pass alerts again.
    evaluator.setRefireSeconds(0);
    evaluator.check();
    assertEquals(2, AlertEngine.getHistory().size());
  }

  @Test
  void startCreatesTheTimerAndStopRemovesIt() {
    AlertEngine.addRule(rule("breaker-open", AlertRuleEvaluator.METRIC_CIRCUIT_STATE, "gt", 0));
    evaluator.setIntervalSeconds(1);
    evaluator.start();
    assertEquals(1, AlertRuleEvaluator.runningCount());
    assertTrue(evaluator.isRunning());

    evaluator.stop();
    assertEquals(0, AlertRuleEvaluator.runningCount());
    assertFalse(evaluator.isRunning());
  }

  @Test
  void evaluatedMetricWithoutARuleIsNotEvaluated() {
    // A rule for another metric must not be evaluated by this pass, and evaluating an unmatched
    // metric must not touch the history.
    AlertEngine.addRule(rule("other", "something_else", "gt", 0));
    CircuitBreakerRegistry.setProvider(() -> openBreaker("hook-a"));
    evaluator.check();

    assertNotNull(AlertEngine.getHistory());
    assertTrue(AlertEngine.getHistory().isEmpty());
    assertEquals(1, AlertEngine.getRules().size(), "the unrelated rule is still registered");
  }

  private static List<CircuitBreakerView> openBreaker(final String name) {
    return Collections.<CircuitBreakerView>singletonList(
        new CircuitBreakerView() {
          @Override
          public String getInterceptorName() {
            return name;
          }

          @Override
          public boolean isOpen() {
            return true;
          }

          @Override
          public int getConsecutiveFailures() {
            return 5;
          }

          @Override
          public int getConsecutiveSlow() {
            return 0;
          }

          @Override
          public long getTimesTripped() {
            return 1;
          }
        });
  }

  private static CircuitBreakerView closed() {
    return new CircuitBreakerView() {
      @Override
      public String getInterceptorName() {
        return "hook-closed";
      }

      @Override
      public boolean isOpen() {
        return false;
      }

      @Override
      public int getConsecutiveFailures() {
        return 0;
      }

      @Override
      public int getConsecutiveSlow() {
        return 0;
      }

      @Override
      public long getTimesTripped() {
        return 0;
      }
    };
  }
}
