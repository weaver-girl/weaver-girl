package com.github.cc11001100.weavergirl.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.alert.AlertChannel;
import com.github.cc11001100.weavergirl.api.alert.AlertEngine;
import com.github.cc11001100.weavergirl.api.alert.AlertEvent;
import com.github.cc11001100.weavergirl.api.alert.AlertRule;
import com.github.cc11001100.weavergirl.core.alert.AlertChannelRegistrar;
import com.github.cc11001100.weavergirl.core.alert.AlertRuleEvaluator;
import com.github.cc11001100.weavergirl.core.alert.AlertRuleRegistrar;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code alertRules} in a {@code weaver.yml} must reach the engine.
 *
 * <p>Before T6 the YAML loader bound the block and nothing read it, so a configured rule was inert
 * in every launch. These tests go through the real parse path ({@link
 * YamlConfigLoader#loadFromString}) into the registrar the bootstrap calls, and assert the rules
 * are on the process-wide {@link AlertEngine} — the object {@code /alerts} renders.
 */
class AlertYamlWiringTest {

  private YamlConfigLoader loader;

  @BeforeEach
  void fresh() {
    AlertEngine.clear();
    loader = new YamlConfigLoader();
  }

  @AfterEach
  void cleanup() {
    AlertEngine.clear();
    AlertRuleEvaluator.stopAllForTest();
  }

  private static final String YAML =
      "alertRules:\n"
          + "  - name: high-error-rate\n"
          + "    type: high_error_rate\n"
          + "    metric: error_rate\n"
          + "    operator: gt\n"
          + "    threshold: 0.1\n"
          + "    severity: critical\n"
          + "    message: too many failing callbacks\n"
          + "  - name: slow-call\n"
          + "    type: slow_call\n"
          + "    metric: duration_ms\n"
          + "    operator: gt\n"
          + "    threshold: 200\n"
          + "    windowMs: 60000\n"
          + "  - name: disabled-rule\n"
          + "    metric: error_rate\n"
          + "    threshold: 0\n"
          + "    enabled: false\n";

  @Test
  void rulesInAWeaverYmlReachTheProcessWideEngine() {
    WeaverConfig config = loader.loadFromString(YAML, new DefaultInterceptorRegistry());

    assertEquals(3, config.getAlertRules().size(), "the block is bound to the model");
    List<AlertRule> registered = AlertRuleRegistrar.register(config);

    assertEquals(2, registered.size(), "the disabled rule is skipped");
    assertNotNull(find("high-error-rate"), "the enabled rule is on the engine /alerts reads");
    assertEquals("error_rate", find("high-error-rate").getMetric());
    assertEquals(0.1, find("high-error-rate").getThreshold(), 0.001);
    assertEquals("critical", find("high-error-rate").getSeverity());
    assertNotNull(find("slow-call"));
    assertEquals("duration_ms", find("slow-call").getMetric());
    assertEquals(200.0, find("slow-call").getThreshold(), 0.001);
    assertFalse(AlertEngine.getRules().isEmpty());
    assertEquals(2, AlertEngine.getRules().size());
  }

  @Test
  void aRuleWithoutAMetricIsSkippedAndTheRestSurvive() {
    String yaml =
        "alertRules:\n"
            + "  - name: broken\n"
            + "    threshold: 1\n"
            + "  - name: good\n"
            + "    metric: error_rate\n"
            + "    threshold: 0.5\n";
    WeaverConfig config = loader.loadFromString(yaml, new DefaultInterceptorRegistry());

    List<AlertRule> registered = AlertRuleRegistrar.register(config);

    assertEquals(1, registered.size(), "the metric-less rule must be skipped, not abort the load");
    assertEquals("good", registered.get(0).getName());
  }

  @Test
  void anEmptyConfigRegistersNothingAndStartsNoThread() {
    WeaverConfig empty = new WeaverConfig();

    assertTrue(AlertRuleRegistrar.register(empty).isEmpty());
    assertTrue(AlertRuleRegistrar.register(null).isEmpty());
    assertTrue(AlertEngine.getRules().isEmpty());
    assertEquals(0, AlertRuleEvaluator.runningCount(), "no rule means no timer");
  }

  @Test
  void aLaunchWithNoAlertRulesAddsNoChannel() {
    List<AlertChannel> channels =
        AlertChannelRegistrar.register(Collections.<String, String>emptyMap());

    assertTrue(channels.isEmpty());
    assertTrue(AlertEngine.getChannels().isEmpty(), "the default launch keeps its old behaviour");
  }

  @Test
  void alertLogAndAlertWebhookOpenChannels() {
    Map<String, String> options = new HashMap<>();
    options.put("alertLog", "true");
    options.put("alertWebhook", "http://127.0.0.1:1/hook");

    List<AlertChannel> channels = AlertChannelRegistrar.register(options);

    assertEquals(2, channels.size(), "both named channels are registered");
    assertEquals(2, AlertEngine.getChannels().size());
    AlertChannelRegistrar.unregister(channels);
    assertTrue(AlertEngine.getChannels().isEmpty(), "unregister withdraws them again");
  }

  @Test
  void anInvalidWebhookUrlIsReportedAndNotRegistered() {
    Map<String, String> options = new HashMap<>();
    options.put("alertWebhook", "not a url");

    List<AlertChannel> channels = AlertChannelRegistrar.register(options);

    assertTrue(channels.isEmpty());
    assertTrue(AlertEngine.getChannels().isEmpty());
  }

  @Test
  void topLevelAlertChannelKeysSurviveAsPluginOptions() {
    // alertLog / alertWebhook are scalars, so they are plugin options, which is what the registrar
    // reads. A YAML launch and an agent-argument launch therefore configure the same thing.
    String yaml = "alertLog: true\nalertWebhook: http://127.0.0.1:1/hook\n";
    WeaverConfig config = loader.loadFromString(yaml, new DefaultInterceptorRegistry());

    assertEquals("true", config.getPluginConfig().get("alertLog"));
    assertEquals("http://127.0.0.1:1/hook", config.getPluginConfig().get("alertWebhook"));
  }

  @Test
  void aRegisterThenUnregisterLeavesNoRuleBehind() {
    WeaverConfig config = loader.loadFromString(YAML, new DefaultInterceptorRegistry());
    List<AlertRule> registered = AlertRuleRegistrar.register(config);

    assertEquals(2, AlertRuleRegistrar.unregister(registered));
    assertTrue(AlertEngine.getRules().isEmpty());
  }

  /** A rule registered by another plugin under the same name must survive our withdrawal. */
  @Test
  void unregisterRemovesOnlyOurOwnInstances() {
    WeaverConfig config = loader.loadFromString(YAML, new DefaultInterceptorRegistry());
    List<AlertRule> ours = AlertRuleRegistrar.register(config);

    AlertRule theirs =
        AlertRule.builder()
            .name("high-error-rate")
            .metric("error_rate")
            .threshold(0.9)
            .build();
    AlertEngine.addRule(theirs);
    assertEquals(0.9, find("high-error-rate").getThreshold(), 0.001);

    assertEquals(1, AlertRuleRegistrar.unregister(ours), "only the still-registered rule is ours");
    assertEquals(0.9, find("high-error-rate").getThreshold(), 0.001);
  }

  /** A channel that received an alert through the real evaluate path saw an AlertEvent. */
  @Test
  void aRuleRegisteredFromYamlFiresIntoAChannel() {
    List<AlertEvent> received = new ArrayList<>();
    AlertEngine.addChannel(received::add);
    WeaverConfig config = loader.loadFromString(YAML, new DefaultInterceptorRegistry());
    AlertRuleRegistrar.register(config);

    // Drive the evaluator the way the timer does: no recorded state, then a reported error.
    AlertRuleEvaluator evaluator = new AlertRuleEvaluator();
    evaluator.setRefireSeconds(0);
    com.github.cc11001100.weavergirl.core.status.AgentStatus.getInstance().reset();
    evaluator.check();
    for (int i = 0; i < 4; i++) {
      // One success, three failures: 0.75, over this YAML rule's 0.1 threshold.
      com.github.cc11001100.weavergirl.core.status.AgentStatus.getInstance()
          .recordInterceptorInvocation("hook-a", i < 1, 1_000_000L);
    }
    evaluator.check();

    assertEquals(1, received.size(), "the YAML rule fired and reached the channel");
    assertEquals("high-error-rate", received.get(0).getRuleName());
    assertEquals(0.75, received.get(0).getActualValue(), 0.001);
  }

  private static AlertRule find(String name) {
    for (AlertRule rule : AlertEngine.getRules()) {
      if (name.equals(rule.getName())) {
        return rule;
      }
    }
    return null;
  }
}
