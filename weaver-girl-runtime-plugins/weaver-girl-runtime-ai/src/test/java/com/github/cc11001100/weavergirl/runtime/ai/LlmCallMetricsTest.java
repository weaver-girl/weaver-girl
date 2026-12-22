package com.github.cc11001100.weavergirl.runtime.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.ai.llm.LlmCall;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmException;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmUsage;
import com.github.cc11001100.weavergirl.api.metrics.MetricRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The one metric path: a model call becomes latency, token and failure samples. */
class LlmCallMetricsTest {

  @AfterEach
  void tearDown() {
    MetricRegistry.clear();
  }

  @Test
  void aSuccessfulCallRecordsLatencyAndUsage() {
    MetricRegistry.clear();
    AiControlPlugin.LlmCallMetrics metrics = new AiControlPlugin.LlmCallMetrics();
    metrics.onCall(
        LlmCall.completed("m", 120, 1, LlmUsage.of(5, 2, 7)));
    assertEquals(1, MetricRegistry.snapshot(AiControlPlugin.LlmCallMetrics.METRIC_DURATION).getCount());
    assertEquals(120.0, MetricRegistry.snapshot(AiControlPlugin.LlmCallMetrics.METRIC_DURATION).getSum(), 1e-9);
    assertEquals(1, MetricRegistry.snapshot(AiControlPlugin.LlmCallMetrics.METRIC_PROMPT_TOKENS).getCount());
    assertEquals(5.0, MetricRegistry.snapshot(AiControlPlugin.LlmCallMetrics.METRIC_PROMPT_TOKENS).getSum(), 1e-9);
    assertEquals(
        2.0, MetricRegistry.snapshot(AiControlPlugin.LlmCallMetrics.METRIC_COMPLETION_TOKENS).getSum(), 1e-9);
    // A success records no failure sample.
    assertTrue(
        MetricRegistry.snapshot(AiControlPlugin.LlmCallMetrics.METRIC_FAILED) == null
            || MetricRegistry.snapshot(AiControlPlugin.LlmCallMetrics.METRIC_FAILED).getCount() == 0);
  }

  @Test
  void aFailedCallRecordsAFailureSampleAndNoUsageWhenUnreported() {
    MetricRegistry.clear();
    AiControlPlugin.LlmCallMetrics metrics = new AiControlPlugin.LlmCallMetrics();
    metrics.onCall(
        LlmCall.failed("m", 50, 1, LlmUsage.NONE, new LlmException("down", true)));
    assertEquals(1.0, MetricRegistry.snapshot(AiControlPlugin.LlmCallMetrics.METRIC_FAILED).getSum(), 1e-9);
    assertTrue(
        MetricRegistry.snapshot(AiControlPlugin.LlmCallMetrics.METRIC_PROMPT_TOKENS) == null,
        "an unreported usage produces no token sample");
  }

  @Test
  void aListenerNeverThrowsIntoTheClient() {
    // The metric layer swallows its own failure; the client isolates it again in record().
    new AiControlPlugin.LlmCallMetrics().onCall(null);
  }
}
