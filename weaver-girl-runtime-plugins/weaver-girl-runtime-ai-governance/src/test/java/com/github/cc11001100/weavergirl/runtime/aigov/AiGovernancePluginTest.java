package com.github.cc11001100.weavergirl.runtime.aigov;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.ai.decision.Subject;
import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventListener;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The governance plugin's two halves without a real agent: the hook audit rules, the triage subject
 * builder and the event-type filter, and the install/uninstall lifecycle of the reviewer slot.
 */
class AiGovernancePluginTest {

  @AfterEach
  void tearDown() {
    com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.clear();
    InterceptorEventPublisher.getInstance().clearHistory();
    AiSupportState.reset();
  }

  // ===== The hook reviewer's audit rules =====

  @Test
  void aPointcutNamingTheAgentsOwnClassesIsRefused() {
    AiGovernancePlugin.HookReviewer reviewer = new AiGovernancePlugin.HookReviewer();
    String reason =
        reviewer.review(
            "self", "execution(* com.github.cc11001100.weavergirl..*(..))", null, null, "STANDARD");
    assertNotNull(reason, "weaving the agent into its own advice must be refused");
    assertTrue(reason.contains("agent"), reason);
  }

  @Test
  void aPointcutOverJdkCoreIsRefused() {
    AiGovernancePlugin.HookReviewer reviewer = new AiGovernancePlugin.HookReviewer();
    assertNotNull(
        reviewer.review("jdk", "execution(* java..*(..))", null, null, "STANDARD"));
    assertNotNull(
        reviewer.review("servlet", "subclassOf(javax.servlet.Servlet)", null, null, "STANDARD"));
  }

  @Test
  void aBlanketPointcutIsRefusedButACatchAllIsNot() {
    AiGovernancePlugin.HookReviewer reviewer = new AiGovernancePlugin.HookReviewer();
    assertNotNull(reviewer.review("all", "execution(* *(..))", null, null, "STANDARD"));
    assertNotNull(reviewer.review("any", null, null, null, "STANDARD"));
    // A catch hook with no pointcut observes every exception, which is legitimate.
    assertNull(
        reviewer.review(
            "catch-all", null, null, "java.lang.Throwable", "CATCH"),
        "an all-exception catch hook is an observation, not a blanket weave");
  }

  @Test
  void anOrdinaryHookPasses() {
    AiGovernancePlugin.HookReviewer reviewer = new AiGovernancePlugin.HookReviewer();
    assertNull(
        reviewer.review(
            "controllers",
            "execution(* com.example..Controller.*(..))",
            null,
            null,
            "STANDARD"));
    assertNull(reviewer.review("orders-field", null, "com.example.Order", "status", "FIELD"));
  }

  // ===== Triage subject and event filter =====

  @Test
  void triageJudgesConfiguredAndErrorTypesOnly() {
    IncidentTriage triage = new IncidentTriage("ai-governance", "iast-finding,slow-query");
    assertTrue(triage.wants(event("iast-finding")));
    assertTrue(triage.wants(event("slow-query")));
    assertTrue(triage.wants(event("slow-kafka-error")), "any -error event is triaged");
    assertFalse(triage.wants(event("ai-decision")), "a verdict is never re-triaged");
    assertFalse(triage.wants(event("slow-kafka")));
  }

  @Test
  void triageAllCoversEveryEvent() {
    IncidentTriage triage = new IncidentTriage("ai-governance", "all");
    assertTrue(triage.wants(event("anything")));
  }

  @Test
  void theTriageSubjectCarriesTheEventEvidenceAndBoundsThePayload() {
    InterceptorEvent event =
        InterceptorEvent.builder()
            .type("slow-query")
            .plugin("jdbc")
            .className("com.example.Repo")
            .methodName("find")
            .durationMs(2500)
            .attribute("sql", "select * from t where a='" + repeat('x', 400) + "'")
            .build();
    Subject subject = IncidentTriage.subjectOf(event);
    assertEquals("slow-query", subject.getCategory());
    assertTrue(subject.getDescription().contains("com.example.Repo#find"), subject.getDescription());
    assertTrue(subject.getDescription().contains("2500ms"));
    assertNotNull(subject.getPayload());
    assertTrue(subject.getPayload().length() <= IncidentTriage.MAX_ATTRIBUTE_CHARS + 40,
        "one attribute is bounded");
    assertEquals(2500L, subject.getSignals().get("durationMs"));
    assertEquals("jdbc", subject.getSignals().get("plugin"));
  }

  // ===== Lifecycle =====

  @Test
  void theReviewerSlotAcceptsTheFirstInstallerAndReleasesOnlyItsOwn() {
    AiGovernancePlugin.HookReviewer first = new AiGovernancePlugin.HookReviewer();
    AiGovernancePlugin.HookReviewer second = new AiGovernancePlugin.HookReviewer();
    assertTrue(com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.install(first));
    assertFalse(
        com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.install(second),
        "first installer wins");
    assertTrue(
        com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.uninstall(first));
    assertNull(com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.get());
    assertFalse(com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.uninstall(second));
  }

  // ===== helpers =====

  /**
   * A plugin context that satisfies the SPI without the whole agent. The plugin's {@code init}
   * only reads keys and registers a listener, so the config map is all it needs.
   *
   * @param keysAndValues alternating keys and values
   * @return the context
   */
  private static PluginContext context(String... keysAndValues) {
    final java.util.Map<String, String> config = new java.util.LinkedHashMap<>();
    for (int i = 0; i + 1 < keysAndValues.length; i += 2) {
      config.put(keysAndValues[i], keysAndValues[i + 1]);
    }
    return new PluginContext() {
      @Override
      public String getPluginName() {
        return "ai-governance";
      }

      @Override
      public InterceptorRegistry getRegistry() {
        return null;
      }

      @Override
      public String getConfig(String key) {
        return config.get(key);
      }

      @Override
      public String getConfig(String key, String defaultValue) {
        String value = config.get(key);
        return value != null ? value : defaultValue;
      }

      @Override
      public java.util.Map<String, String> getAllConfig() {
        return new java.util.LinkedHashMap<>(config);
      }
    };
  }

  @Test
  void initInstallsTheReviewerOnlyWhenTheKeyIsOn() {
    AiGovernancePlugin plugin = new AiGovernancePlugin();
    plugin.init(context("aiReviewHooks", "true"));
    assertNotNull(com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.get());
    plugin.destroy();
    assertNull(com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.get());

    AiGovernancePlugin off = new AiGovernancePlugin();
    assertFalse(off.isEnabled(context()));
    off.init(context());
    assertNull(com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.get());
  }

  @Test
  void withTriageOnThePluginSubscribesToTheEventBus() {
    AiGovernancePlugin plugin = new AiGovernancePlugin();
    plugin.init(context("aiTriage", "true"));
    assertEquals(1, InterceptorEventPublisher.getInstance().getListenerCount());
    plugin.destroy();
    assertEquals(0, InterceptorEventPublisher.getInstance().getListenerCount());
  }

  @Test
  void aRulePackWinsOverTheSharedPipelineWithoutAModel() throws Exception {
    String pack =
        "{\"name\":\"triage-pack\",\"confirmedAt\":0.5,\"suspiciousAt\":0.2,"
            + "\"deferWhenNoSignal\":true,"
            + "\"rules\":[{\"weight\":0.6,\"signal\":\"durationMs\",\"numericAtLeast\":1000,"
            + "\"reason\":\"slow\"}]}";
    AiGovernancePlugin plugin = new AiGovernancePlugin();
    plugin.init(context("aiTriage", "true", "aiTriageRules", pack));
    InterceptorEventPublisher.getInstance().clearHistory();
    InterceptorEventPublisher.getInstance()
        .publish(
            InterceptorEvent.builder()
                .type("slow-query")
                .plugin("jdbc")
                .durationMs(2500)
                .build());
    long deadline = System.currentTimeMillis() + 3000;
    com.github.cc11001100.weavergirl.api.event.InterceptorEvent verdict = null;
    do {
      for (com.github.cc11001100.weavergirl.api.event.InterceptorEvent candidate :
          InterceptorEventPublisher.getInstance().getHistory()) {
        if (com.github.cc11001100.weavergirl.api.ai.AiSupport.DECISION_EVENT_TYPE
            .equals(candidate.getType())) {
          verdict = candidate;
          break;
        }
      }
      if (verdict != null) {
        break;
      }
      Thread.sleep(20);
    } while (System.currentTimeMillis() < deadline);
    assertNotNull(verdict, "the rule pack must judge a slow event");
    assertEquals("triage-pack", verdict.getAttributes().get("engine"));
    assertEquals("CONFIRMED", verdict.getAttributes().get("verdict"));
    plugin.destroy();
  }

  @Test
  void aRulePackThatDefersLeavesTheSubjectToTheSharedPipeline() throws Exception {
    String pack =
        "{\"name\":\"narrow-pack\",\"confirmedAt\":0.5,\"suspiciousAt\":0.2,"
            + "\"deferWhenNoSignal\":true,"
            + "\"rules\":[{\"weight\":0.6,\"signal\":\"never\",\"equals\":true}]}";
    AiGovernancePlugin plugin = new AiGovernancePlugin();
    plugin.init(context("aiTriage", "true", "aiTriageRules", pack));
    // No pipeline installed, and the pack defers: the incident reaches no verdict, and nothing is
    // published. The point is that the deferring pack did not crash or answer a false positive.
    InterceptorEventPublisher.getInstance().clearHistory();
    InterceptorEventPublisher.getInstance()
        .publish(InterceptorEvent.builder().type("slow-query").plugin("jdbc").build());
    Thread.sleep(60);
    for (com.github.cc11001100.weavergirl.api.event.InterceptorEvent event :
        InterceptorEventPublisher.getInstance().getHistory()) {
      assertFalse(
          com.github.cc11001100.weavergirl.api.ai.AiSupport.DECISION_EVENT_TYPE
              .equals(event.getType()),
          "a deferring pack with no pipeline must not invent a verdict");
    }
    plugin.destroy();
  }

  @Test
  void aMalformedRulePackIsIgnoredRatherThanBreakingTriage() {
    AiGovernancePlugin plugin = new AiGovernancePlugin();
    plugin.init(context("aiTriage", "true", "aiTriageRules", "not a rule set"));
    assertEquals(1, InterceptorEventPublisher.getInstance().getListenerCount());
    plugin.destroy();
  }

  @Test
  void aTriageJudgementIsPublishedAsOneDecisionEvent() throws Exception {
    // A floor that finds everything confirmed, so the judgement reaches the bus deterministically.
    com.github.cc11001100.weavergirl.api.ai.AiServices.install(
        null,
        new com.github.cc11001100.weavergirl.api.ai.decision.DecisionPipeline(
            new com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine(
                "triage-floor", 0.0, 0.1, 0.05, null)));
    AiGovernancePlugin plugin = new AiGovernancePlugin();
    plugin.init(context("aiTriage", "true"));
    InterceptorEventPublisher.getInstance().clearHistory();
    InterceptorEventPublisher.getInstance()
        .publish(event("iast-finding"));
    long deadline = System.currentTimeMillis() + 5000;
    com.github.cc11001100.weavergirl.api.event.InterceptorEvent verdict = null;
    do {
      for (com.github.cc11001100.weavergirl.api.event.InterceptorEvent candidate :
          InterceptorEventPublisher.getInstance().getHistory()) {
        if (com.github.cc11001100.weavergirl.api.ai.AiSupport.DECISION_EVENT_TYPE
            .equals(candidate.getType())) {
          verdict = candidate;
          break;
        }
      }
      if (verdict != null) {
        break;
      }
      Thread.sleep(20);
    } while (System.currentTimeMillis() < deadline);
    assertNotNull(verdict, "the triage must publish a verdict");
    assertEquals("ai-governance", verdict.getPlugin());
    assertEquals("triage-floor", verdict.getAttributes().get("engine"));
    plugin.destroy();
  }

  @Test
  void theTriageRulePackIsAlsoReachableByItsPipelineName() throws Exception {
    String pack =
        "{\"name\":\"triage-pack\",\"confirmedAt\":0.5,\"suspiciousAt\":0.2,"
            + "\"deferWhenNoSignal\":true,"
            + "\"rules\":[{\"weight\":0.6,\"signal\":\"durationMs\",\"numericAtLeast\":1000,"
            + "\"reason\":\"slow\"}]}";
    AiGovernancePlugin plugin = new AiGovernancePlugin();
    plugin.init(context("aiTriage", "true", "aiTriageRules", pack));
    assertNotNull(
        com.github.cc11001100.weavergirl.api.ai.AiServices.pipeline(
            AiGovernancePlugin.TRIAGE_PIPELINE),
        "the triage pipeline must be registered by name, not just declared");
    com.github.cc11001100.weavergirl.api.ai.decision.Subject slow =
        com.github.cc11001100.weavergirl.api.ai.decision.Subject.builder()
            .id("slow-1")
            .signal("durationMs", 2500)
            .build();
    com.github.cc11001100.weavergirl.api.ai.decision.Decision decision =
        com.github.cc11001100.weavergirl.api.ai.AiServices.evaluate(
            AiGovernancePlugin.TRIAGE_PIPELINE, slow);
    assertEquals("triage-pack", decision.getEngine());
    plugin.destroy();
    assertNull(
        com.github.cc11001100.weavergirl.api.ai.AiServices.pipeline(
            AiGovernancePlugin.TRIAGE_PIPELINE),
        "destroy() withdraws the registered pipeline");
  }

  private static InterceptorEvent event(String type) {
    return InterceptorEvent.builder().type(type).plugin("test").build();
  }

  private static String repeat(char c, int times) {
    StringBuilder out = new StringBuilder(times);
    for (int i = 0; i < times; i++) {
      out.append(c);
    }
    return out.toString();
  }

  /** Holds the AI facade state between tests, restoring nothing but the workers. */
  static final class AiSupportState {

    static void reset() {
      com.github.cc11001100.weavergirl.api.ai.AiServices.shutdown();
    }
  }
}
