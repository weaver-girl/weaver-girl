package com.github.cc11001100.weavergirl.core.config;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.api.alert.AlertEvent;
import com.github.cc11001100.weavergirl.api.alert.AlertRule;
import com.github.cc11001100.weavergirl.core.alert.DefaultAlertEngine;
import org.junit.jupiter.api.Test;

class AlertConfigIntegrationTest {

  @Test
  void alertRuleConfig_toAlertRule_convertsCorrectly() {
    WeaverConfig.AlertRuleConfig config = new WeaverConfig.AlertRuleConfig();
    config.setName("high-cpu");
    config.setType("slow_call");
    config.setMetric("cpu_usage");
    config.setOperator("gte");
    config.setThreshold(80.0);
    config.setSeverity("critical");
    config.setMessage("CPU usage too high");

    AlertRule rule = config.toAlertRule();
    assertEquals("high-cpu", rule.getName());
    assertEquals("slow_call", rule.getType());
    assertEquals("cpu_usage", rule.getMetric());
    assertEquals("gte", rule.getOperator());
    assertEquals(80.0, rule.getThreshold(), 0.01);
    assertEquals("critical", rule.getSeverity());
    assertEquals("CPU usage too high", rule.getMessage());
    assertTrue(rule.isEnabled());
  }

  @Test
  void alertRuleConfig_defaults_areCorrect() {
    WeaverConfig.AlertRuleConfig config = new WeaverConfig.AlertRuleConfig();
    config.setName("test-rule");
    config.setMetric("test-metric");

    AlertRule rule = config.toAlertRule();
    assertEquals("custom", rule.getType());
    assertEquals("gt", rule.getOperator());
    assertEquals(60000, rule.getWindowMs());
    assertEquals("warning", rule.getSeverity());
  }

  @Test
  void weaverConfig_alertRules_defaultIsEmpty() {
    WeaverConfig config = new WeaverConfig();
    assertNotNull(config.getAlertRules());
    assertTrue(config.getAlertRules().isEmpty());
  }

  @Test
  void alertRuleConfigs_canBeRegisteredInEngine() {
    DefaultAlertEngine engine = new DefaultAlertEngine();

    WeaverConfig.AlertRuleConfig config1 = new WeaverConfig.AlertRuleConfig();
    config1.setName("high-cpu");
    config1.setMetric("cpu_usage");
    config1.setThreshold(80);

    WeaverConfig.AlertRuleConfig config2 = new WeaverConfig.AlertRuleConfig();
    config2.setName("high-memory");
    config2.setMetric("memory_usage");
    config2.setThreshold(90);
    config2.setSeverity("critical");

    engine.addRule(config1.toAlertRule());
    engine.addRule(config2.toAlertRule());

    assertEquals(2, engine.getRules().size());

    // Verify evaluation works
    java.util.List<AlertEvent> alerts = engine.evaluate("cpu_usage", 85);
    assertEquals(1, alerts.size());
    assertEquals("high-cpu", alerts.get(0).getRuleName());
  }

  /**
   * The end-to-end promise of the {@code alertWebhook} launch option: a configured webhook channel
   * receives the JSON body of the alert a YAML rule fired. The receiver is a loopback
   * {@code HttpServer}: no external network, no fixed port.
   */
  @Test
  void aWebhookChannelFromLaunchOptionsReceivesTheAlertAYamlRuleFired() throws Exception {
    com.sun.net.httpserver.HttpServer receiver =
        com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    final java.util.concurrent.atomic.AtomicReference<String> body =
        new java.util.concurrent.atomic.AtomicReference<>();
    receiver.createContext(
        "/hook",
        exchange -> {
          java.io.BufferedReader reader =
              new java.io.BufferedReader(
                  new java.io.InputStreamReader(exchange.getRequestBody()));
          body.set(reader.lines().collect(java.util.stream.Collectors.joining("\n")));
          exchange.sendResponseHeaders(200, 0);
          exchange.getResponseBody().close();
        });
    receiver.start();
    try {
      int port = receiver.getAddress().getPort();
      java.util.Map<String, String> options = new java.util.HashMap<>();
      options.put("alertWebhook", "http://127.0.0.1:" + port + "/hook");
      com.github.cc11001100.weavergirl.api.alert.AlertChannel channel =
          com.github.cc11001100.weavergirl.core.alert.AlertChannelRegistrar.register(options).get(0);

      WeaverConfig.AlertRuleConfig entry = new WeaverConfig.AlertRuleConfig();
      entry.setName("webhook-rule");
      entry.setMetric("error_rate");
      entry.setThreshold(0.5);
      entry.setSeverity("critical");
      com.github.cc11001100.weavergirl.api.alert.AlertEngine.addRule(entry.toAlertRule());

      com.github.cc11001100.weavergirl.api.alert.AlertEngine.evaluate("error_rate", 0.75);

      for (int waited = 0; waited < 50 && body.get() == null; waited++) {
        Thread.sleep(100);
      }
      assertNotNull(body.get(), "the webhook must have received a POST");
      assertTrue(body.get().contains("webhook-rule"));
      assertTrue(body.get().contains("\"critical\""));
      assertTrue(body.get().contains("0.75"));
      com.github.cc11001100.weavergirl.api.alert.AlertEngine.removeChannel(channel);
    } finally {
      receiver.stop(0);
      com.github.cc11001100.weavergirl.api.alert.AlertEngine.clear();
    }
  }
}
