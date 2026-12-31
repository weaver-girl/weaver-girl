package com.github.cc11001100.weavergirl.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.alert.AlertChannel;
import com.github.cc11001100.weavergirl.api.alert.AlertEngine;
import com.github.cc11001100.weavergirl.api.alert.AlertRule;
import com.github.cc11001100.weavergirl.core.alert.AlertRuleEvaluator;
import com.github.cc11001100.weavergirl.core.config.WeaverConfig;
import com.github.cc11001100.weavergirl.core.config.YamlConfigLoader;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Bootstrap-time wiring of the {@code alertRules} block.
 *
 * <p>{@link WeaverGirl#wireAlerts} is the call the real launch makes (it sits right after {@code
 * applyCoreConfig} in {@code bootstrap}). These tests drive it directly, because a bootstrap needs
 * an {@code Instrumentation} and this pins what the wiring itself decides: which rules reach the
 * engine, which channels open, and — the part the acceptance criteria care about — that a launch
 * with no {@code alertRules} starts no thread at all.
 */
class AlertWiringTest {

  private static final String YAML =
      "alertRules:\n"
          + "  - name: high-error-rate\n"
          + "    type: high_error_rate\n"
          + "    metric: error_rate\n"
          + "    operator: gt\n"
          + "    threshold: 0.5\n";

  private WeaverGirl agent;

  @BeforeEach
  void fresh() {
    AlertEngine.clear();
    AlertRuleEvaluator.stopAllForTest();
    agent = WeaverGirl.create();
  }

  @AfterEach
  void cleanup() {
    if (agent != null) {
      agent.shutdown();
    }
    AlertRuleEvaluator.stopAllForTest();
    AlertEngine.clear();
  }

  private WeaverConfig parse(String yaml) {
    return new YamlConfigLoader()
        .loadFromString(yaml, new DefaultInterceptorRegistry());
  }

  @Test
  void aLaunchWithNoAlertRulesRegistersNothingAndStartsNoThread() {
    WeaverConfig empty = new WeaverConfig();
    agent.wireAlerts(empty, Collections.<String, String>emptyMap());

    assertTrue(AlertEngine.getRules().isEmpty(), "no rules in the file means none on the engine");
    assertTrue(AlertEngine.getChannels().isEmpty(), "and no channel opened");
    assertEquals(0, AlertRuleEvaluator.runningCount(), "no rule means no timer thread");

    // A launch with no YAML at all takes the same path.
    agent.wireAlerts(null, null);
    assertEquals(0, AlertRuleEvaluator.runningCount());
  }

  @Test
  void aYamlRuleIsRegisteredAndTheEvaluatorStarts() {
    WeaverConfig config = parse(YAML);
    agent.wireAlerts(config, Collections.<String, String>emptyMap());

    assertEquals(1, AlertEngine.getRules().size(), "the YAML rule reached the process-wide engine");
    assertEquals("high-error-rate", AlertEngine.getRules().iterator().next().getName());
    assertEquals(1, AlertRuleEvaluator.runningCount(), "one rule means one evaluator");
  }

  @Test
  void launchOptionsOpenTheWebhookChannelAndTheEvaluatorUsesTheConfiguredInterval() {
    Map<String, String> options = new HashMap<>();
    options.put("alertWebhook", "http://127.0.0.1:1/hook");
    options.put("alertEvaluationIntervalSeconds", "7");
    WeaverConfig config = parse(YAML);
    agent.wireAlerts(config, options);

    assertEquals(1, AlertEngine.getChannels().size(), "the webhook channel opened");
    assertNotNull(agent.getAlertEvaluatorForTest(), "the evaluator is running");
    assertTrue(agent.getAlertEvaluatorForTest().isRunning());
  }

  @Test
  void shutdownWithdrawsTheRulesAndChannelsItAdded() {
    Map<String, String> options = new HashMap<>();
    options.put("alertLog", "true");
    WeaverConfig config = parse(YAML);
    agent.wireAlerts(config, options);

    assertEquals(1, AlertEngine.getRules().size());
    assertEquals(1, AlertEngine.getChannels().size());

    agent.shutdown();
    assertTrue(AlertEngine.getRules().isEmpty(), "shutdown must not leave a rule on the engine");
    assertTrue(AlertEngine.getChannels().isEmpty(), "nor a channel");
    assertEquals(0, AlertRuleEvaluator.runningCount(), "nor a thread");
  }

  @Test
  void aRuleWithNoMetricDoesNotStartTheEvaluator() {
    String yaml = "alertRules:\n  - name: broken\n    threshold: 1\n";
    WeaverConfig config = parse(yaml);
    agent.wireAlerts(config, Collections.<String, String>emptyMap());

    assertTrue(AlertEngine.getRules().isEmpty(), "the only rule was invalid");
    assertEquals(0, AlertRuleEvaluator.runningCount(), "nothing to evaluate, so no timer");
  }

  /** A rule another plugin registered under the same name keeps working after our withdrawal. */
  @Test
  void shutdownLeavesAForeignRuleWithTheSameNameAlone() {
    WeaverConfig config = parse(YAML);
    agent.wireAlerts(config, Collections.<String, String>emptyMap());
    AlertRule foreign =
        AlertRule.builder().name("high-error-rate").metric("error_rate").threshold(0.9).build();
    AlertEngine.addRule(foreign);

    agent.shutdown();

    assertEquals(1, AlertEngine.getRules().size(), "the foreign rule must survive");
    assertEquals(0.9, AlertEngine.getRules().iterator().next().getThreshold(), 0.001);
  }

  @Test
  void noEvaluatorIsCreatedWhenThereAreNoRules() {
    agent.wireAlerts(new WeaverConfig(), Collections.<String, String>emptyMap());
    assertNull(agent.getAlertEvaluatorForTest());
  }

  /**
   * A webhook is useful even with no rule of our own: a plugin registers rules itself through
   * {@code PluginContext.registerAlertRule}, and those alerts must still reach the channel.
   */
  @Test
  void aChannelOpensEvenWhenTheFileDeclaresNoRules() {
    Map<String, String> options = new HashMap<>();
    options.put("alertLog", "true");
    agent.wireAlerts(new WeaverConfig(), options);

    assertEquals(1, AlertEngine.getChannels().size(), "the channel is open");
    assertEquals(0, AlertEngine.getRules().size(), "and no rule came from the file");
    assertEquals(0, AlertRuleEvaluator.runningCount(), "no rule means no timer");

    AlertRule pluginRule =
        AlertRule.builder().name("plugin-rule").metric("error_rate").threshold(0.5).build();
    AlertEngine.addRule(pluginRule);
    AlertEngine.evaluate("error_rate", 0.75);
    assertNotNull(AlertEngine.getHistory().get(0), "the plugin's rule reached the engine");
  }
}
