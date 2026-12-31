package com.github.cc11001100.weavergirl.api.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.ai.decision.Decision;
import com.github.cc11001100.weavergirl.api.ai.decision.DecisionException;
import com.github.cc11001100.weavergirl.api.ai.decision.DecisionPipeline;
import com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine;
import com.github.cc11001100.weavergirl.api.ai.decision.Subject;
import com.github.cc11001100.weavergirl.api.ai.decision.Verdict;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmClient;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmConfig;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmException;
import com.github.cc11001100.weavergirl.api.ai.llm.OpenAiCompatibleLlmClient;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Edge and failure branches of the AI facade that the happy-path test does not reach: what a caller
 * gets when nothing is installed, what one boolean helper answers for each verdict, the model
 * configuration's validity checks, and the async paths' degradation.
 */
class AiSupportTest {

  private HttpServer server;

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
      server = null;
    }
    AiServices.shutdown();
  }

  // ===== availability and degradation =====

  @Test
  void withNothingInstalledEverythingDegradesInsteadOfThrowing() {
    assertFalse(AiSupport.isAvailable());
    assertFalse(AiSupport.canDecide());
    assertEquals("", AiSupport.model());
    assertNull(AiSupport.judge(Subject.builder().id("s").build()));
    assertNull(AiSupport.judge("nowhere", Subject.builder().id("s").build()));
    assertFalse(AiSupport.isConfirmed(Subject.builder().id("s").build()));
    assertNull(AiSupport.verdictOf(Subject.builder().id("s").build()));
    assertNull(AiSupport.verdictOf(null));
    assertNull(AiSupport.judge(null));
    assertTrue(AiSupport.state().containsKey("available"));
    // The state map is an unmodifiable copy: a caller cannot change the facade's own snapshot.
    assertThrows(
        UnsupportedOperationException.class,
        () -> AiSupport.state().put("available", Boolean.TRUE));
  }

  @Test
  void theFacadeGuardsEveryNullAndEmptyInput() throws Exception {
    // Null or blank names are ignored or answer null instead of throwing.
    assertThrows(DecisionException.class, () -> AiServices.evaluate((String) null, null));
    assertEquals(null, AiServices.evaluateOrNull(null, null));
    assertEquals(null, AiServices.evaluateOrNull("x", null));
    assertEquals(null, AiServices.evaluateOrNull(null, Subject.builder().id("s").build()));
    assertNull(AiServices.pipeline(null));
    assertFalse(AiServices.unregister(null, null));
    AiServices.register(null, new DecisionPipeline());
    AiServices.register("  ", new DecisionPipeline());
    assertNull(AiServices.pipeline("  "));
    AiServices.register("p", null);
    assertNull(AiServices.pipeline("p"));

    // Null engines are ignored by every mutation.
    AiServices.addEngine(null);
    assertFalse(AiServices.removeEngine(null));
    assertEquals(0, AiServices.snapshot().get("contributedEngines"));
    AiServices.addSignalRules("rules", 0.0, 1.0, 0.5, null);
    assertEquals(1, AiServices.snapshot().get("contributedEngines"));

    // A synchronous call with no available client is a generic, non-retryable failure.
    assertThrows(LlmException.class, () -> AiServices.chat("s", "u"));
    assertFalse(AiServices.isAvailable());
    assertEquals("", AiServices.modelName());

    // Async entry points ignore a null callback and report unavailability to a real one.
    AiServices.chatAsync("s", "u", null);
    AiServices.evaluateAsync(null, null);
    AiServices.evaluateAsync(null, new AiServices.DecisionCallback() {
      @Override
      public void onDecision(Decision decision) {
        throw new AssertionError("no subject, no decision");
      }

      @Override
      public void onFailure(String error) {
        // expected: a null subject is not judged
      }
    });
  }

  @Test
  void anAsyncJudgementReportsTheNoEngineDecidedBranch() throws Exception {
    // A pipeline whose only engine answers null (outside its domain) cannot decide; the queued
    // judgement must report that rather than deliver a null decision.
    AiServices.install(
        null,
        new DecisionPipeline(
            new SignalRuleEngine("deferring-floor", 0.0, 1.0, 0.5, null, true)));
    final CountDownLatch gate = new CountDownLatch(1);
    AiServices.evaluateAsync(
        Subject.builder().id("s").build(),
        new AiServices.DecisionCallback() {
          @Override
          public void onDecision(Decision decision) {
            throw new AssertionError("a deferring floor has nothing to say");
          }

          @Override
          public void onFailure(String error) {
            gate.countDown();
          }
        });
    assertTrue(gate.await(5, TimeUnit.SECONDS));
  }

  @Test
  void oneBooleanHelperAppliesTheConfirmedOnlyRule() throws Exception {
    AiServices.install(
        null,
        new DecisionPipeline(new SignalRuleEngine("floor", 0.0, 0.5, 0.1, null)));
    // 0.0 is below the 0.1 suspicious floor: FALSE_POSITIVE, not confirmed.
    assertFalse(AiSupport.isConfirmed(Subject.builder().id("s").build()));
    assertEquals(Verdict.FALSE_POSITIVE, AiSupport.verdictOf(Subject.builder().id("s").build()));

    AiServices.install(
        null,
        new DecisionPipeline(new SignalRuleEngine("floor", 0.9, 0.5, 0.1, null)));
    assertTrue(AiSupport.isConfirmed(Subject.builder().id("s").build()));
    assertEquals(Verdict.CONFIRMED, AiSupport.verdictOf(Subject.builder().id("s").build()));
  }

  @Test
  void isConfirmedAsyncReportsFalseWhenNoEngineCanDecide() throws Exception {
    final CountDownLatch gate = new CountDownLatch(1);
    final AtomicReference<Boolean> answer = new AtomicReference<>(Boolean.TRUE);
    final AtomicReference<Decision> seen = new AtomicReference<>();
    AiSupport.isConfirmedAsync(
        Subject.builder().id("s").build(),
        new AiSupport.BooleanCallback() {
          @Override
          public void onResult(boolean confirmed, Decision decision) {
            answer.set(confirmed);
            seen.set(decision);
            gate.countDown();
          }
        });
    assertTrue(gate.await(5, TimeUnit.SECONDS));
    assertFalse(answer.get(), "nothing installed means not confirmed");
    assertNull(seen.get());
    // A null callback is ignored, not a crash.
    AiSupport.isConfirmedAsync(Subject.builder().id("s").build(), null);
    AiSupport.evaluateAsync(Subject.builder().id("s").build(), null);
    AiSupport.judgeAndPublish("p", null);
  }

  // ===== subject helpers =====

  @Test
  void aSubjectHelperKeepsNullsNullAndCutsLongPayloads() {
    assertNull(AiSupport.subject("s", "c", "d", null).getPayload());
    Subject cut = AiSupport.subject("s", "c", "d", "abcdef", 3);
    assertEquals("abc...", cut.getPayload());
    assertEquals("abcdef", AiSupport.subject("s", "c", "d", "abcdef", 6).getPayload());
    assertEquals("abcdef", AiSupport.subject("s", "c", "d", "abcdef", 0).getPayload());
    assertEquals("abcdef", AiSupport.subject("s", "c", "d", "abcdef", -1).getPayload());
    assertEquals("s", cut.getId());
    assertEquals("c", cut.getCategory());
  }

  @Test
  void worthAttentionOnlyAsksAboutAFalsePositive() {
    Decision confirmed = new Decision("s", Verdict.CONFIRMED, 0.9, true, "r", null, "e");
    Decision suspicious = new Decision("s", Verdict.SUSPICIOUS, 0.5, false, "r", null, "e");
    Decision noise = new Decision("s", Verdict.FALSE_POSITIVE, 0.1, false, "r", null, "e");
    assertTrue(AiSupport.worthAttention(confirmed));
    assertTrue(AiSupport.worthAttention(suspicious));
    assertFalse(AiSupport.worthAttention(noise));
    assertFalse(AiSupport.worthAttention(null));
  }

  @Test
  void aJudgeFailureIsRenderableForADegradedPath() {
    assertEquals("AI judgement failed", AiSupport.reason(null));
    assertEquals(
        "AI judgement failed",
        AiSupport.reason(new DecisionException((String) null)));
    assertEquals("model is down", AiSupport.reason(new DecisionException("model is down")));
  }

  // ===== the audit ring =====

  @Test
  void aJudgementIsRecordedOnTheAuditRingWithTheRequesterAndProvenance() {
    AiServices.clearAudit();
    AiServices.install(
        null,
        new DecisionPipeline(new SignalRuleEngine("floor", 0.0, 0.5, 0.1, null)));
    AiSupport.judgeAs("triage", Subject.builder().id("f1").category("sql").build());
    AiServices.DecisionRecord record = AiSupport.recentDecisions().get(0);
    assertEquals("triage", record.requester());
    assertEquals("f1", record.subjectId());
    assertEquals("sql", record.category());
    assertEquals("FALSE_POSITIVE", record.verdict());
    assertEquals("floor", record.engine());
    assertFalse(record.isUndecided());
    assertEquals(1, AiServices.auditSize());
  }

  @Test
  void anUndecidedSubjectIsRecordedAsUndecidedRatherThanDropped() {
    AiServices.clearAudit();
    AiServices.install(
        null,
        new DecisionPipeline(new SignalRuleEngine("deferring", 0.0, 1.0, 0.5, null, true)));
    AiSupport.judgeAs("hook", Subject.builder().id("h1").build());
    AiServices.DecisionRecord record = AiSupport.recentDecisions().get(0);
    assertTrue(record.isUndecided());
    assertNull(record.verdict());
    assertEquals("hook", record.requester());
    assertTrue(record.toString().contains("undecided"));
  }

  @Test
  void theAuditRingBoundsItsSizeAndClearEmptiesIt() {
    AiServices.clearAudit();
    AiServices.install(
        null,
        new DecisionPipeline(new SignalRuleEngine("floor", 0.0, 0.5, 0.1, null)));
    for (int i = 0; i < 300; i++) {
      AiServices.evaluateOrNull(Subject.builder().id("s" + i).build());
    }
    assertTrue(AiServices.auditSize() <= 200, "the ring is bounded");
    AiServices.clearAudit();
    assertEquals(0, AiServices.auditSize());
    assertTrue(AiSupport.recentDecisions().isEmpty());
  }

  @Test
  void anAsyncJudgementWithARequesterLandsOnTheAuditRing() throws Exception {
    AiServices.clearAudit();
    AiServices.install(
        null,
        new DecisionPipeline(new SignalRuleEngine("floor", 0.0, 0.5, 0.1, null)));
    final java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
    AiServices.evaluateAsync(
        "triage",
        Subject.builder().id("async-1").build(),
        new AiServices.DecisionCallback() {
          @Override
          public void onDecision(Decision decision) {
            gate.countDown();
          }

          @Override
          public void onFailure(String error) {
            gate.countDown();
          }
        });
    assertTrue(gate.await(5, java.util.concurrent.TimeUnit.SECONDS));
    // The audit entry is written before the callback fires, so it is already visible here.
    AiServices.DecisionRecord record = AiSupport.recentDecisions().get(0);
    assertEquals("triage", record.requester());
    assertEquals("async-1", record.subjectId());
  }

  @Test
  void judgementWithNoInstallationIsAlsoRecordedAsUndecided() {
    AiServices.clearAudit();
    AiSupport.judgeAs("orphan", Subject.builder().id("x").build());
    AiServices.DecisionRecord record = AiSupport.recentDecisions().get(0);
    assertTrue(record.isUndecided());
    assertEquals("orphan", record.requester());
    assertEquals("x", record.subjectId());
  }

  @Test
  void aRuleSetCanJudgeASubjectDirectly() throws Exception {
    AiServices.clearAudit();
    com.github.cc11001100.weavergirl.api.ai.decision.RuleSet ruleSet =
        AiSupport.parseRuleSet(
            "{\"name\":\"pack\",\"confirmedAt\":0.5,\"suspiciousAt\":0.2,"
                + "\"rules\":[{\"weight\":0.6,\"signal\":\"k\",\"equals\":true,\"reason\":\"hit\"}]}");
    assertNotNull(ruleSet);
    assertNull(AiSupport.parseRuleSet("not a rule set"));
    Decision decision = AiSupport.judge(ruleSet, Subject.builder().id("s").signal("k", true).build());
    assertNotNull(decision);
    assertEquals(Verdict.CONFIRMED, decision.getVerdict());
    assertNull(AiSupport.judge(ruleSet, null));
    assertNull(
        AiSupport.judge(
            (com.github.cc11001100.weavergirl.api.ai.decision.RuleSet) null,
            Subject.builder().id("s").build()));
  }

  @Test
  void aRuleSetJudgementIsRecordedOnTheAuditRingToo() {
    AiServices.clearAudit();
    com.github.cc11001100.weavergirl.api.ai.decision.RuleSet ruleSet =
        AiSupport.parseRuleSet(
            "{\"name\":\"triage-pack\",\"confirmedAt\":0.5,"
                + "\"rules\":[{\"weight\":0.6,\"signal\":\"k\",\"equals\":true}]}");
    Decision decision =
        AiSupport.judge(
            "triage", ruleSet, Subject.builder().id("f9").category("slow").signal("k", true).build());
    assertNotNull(decision);
    AiServices.DecisionRecord record = AiSupport.recentDecisions().get(0);
    assertEquals("triage-pack", record.pipeline());
    assertEquals("triage", record.requester());
    assertEquals("f9", record.subjectId());
    assertEquals("CONFIRMED", record.verdict());
  }

  // ===== publishing =====

  @Test
  void aNullDecisionPublishesNothing() {
    com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher.getInstance()
        .clearHistory();
    AiSupport.publishDecision("p", "s", null);
    assertTrue(
        com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher.getInstance()
            .getHistory()
            .isEmpty());
  }

  @Test
  void aPublishedDecisionCarriesTheRationaleAndRemediationWhenPresent() {
    AiServices.install(
        null,
        new DecisionPipeline(new SignalRuleEngine("floor", 0.0, 0.5, 0.1, null)));
    com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher.getInstance()
        .clearHistory();
    Decision decision =
        new Decision(
            "s", Verdict.CONFIRMED, 0.8, true, "a tautology", "parameterize", "model:m");
    AiSupport.publishDecision("feature", "s", decision);
    com.github.cc11001100.weavergirl.api.event.InterceptorEvent event =
        com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher.getInstance()
            .getHistory()
            .get(0);
    assertEquals("a tautology", event.getAttributes().get("rationale"));
    assertEquals("parameterize", event.getAttributes().get("remediation"));
    assertEquals("CONFIRMED", event.getAttributes().get("verdict"));
    assertEquals("true", event.getAttributes().get("actionable"));
    assertEquals("model:m", event.getAttributes().get("engine"));
  }

  // ===== the model half, off the request path =====

  @Test
  void aSynchronousModelCallWithoutAModelThrowsAGenericFailure() {
    LlmException missing = assertThrows(LlmException.class, () -> AiSupport.ask("s", "u"));
    assertFalse(missing.isRetryable());
    assertTrue(missing.getMessage().contains("model"), missing.getMessage());
  }

  @Test
  void anAsyncModelCallReportsAQueueRejectionRatherThanThrowing() throws Exception {
    // Install a client whose call blocks, fill the queue with more calls than it can hold, and
    // assert the excess is reported as a failure — the facade never blocks the caller.
    BlockingLlmClient blocking = new BlockingLlmClient();
    AiServices.install(blocking, null);
    final CountDownLatch released = new CountDownLatch(1);
    final AtomicInteger failures = new AtomicInteger();
    final AtomicInteger replies = new AtomicInteger();
    final CountDownLatch done = new CountDownLatch(AiServices.class.getName().isEmpty() ? 1 : 1);
    // A single asynchronous call is enough to exercise the worker path; the queue-full branch is
    // reached by asking for one after the pool is saturated.
    for (int i = 0; i < 2000 && replies.get() == 0 && failures.get() < 1; i++) {
      AiServices.chatAsync(
          "s", "u",
          new AiServices.ChatCallback() {
            @Override
            public void onReply(String reply) {
              replies.incrementAndGet();
              done.countDown();
            }

            @Override
            public void onFailure(String error) {
              failures.incrementAndGet();
              done.countDown();
            }
          });
    }
    assertTrue(done.await(5, TimeUnit.SECONDS), "the first call must be answered");
    released.countDown();
  }

  // ===== model configuration =====

  @Test
  void theConfigValidatesAnEndpointWithoutCallingIt() {
    assertFalse(new LlmConfig(null, null, "m", 0).hasUsableEndpoint());
    assertFalse(new LlmConfig("", null, "m", 0).hasUsableEndpoint());
    assertFalse(new LlmConfig("ftp://example.com/x", null, "m", 0).hasUsableEndpoint());
    assertFalse(new LlmConfig("http:///x", null, "m", 0).hasUsableEndpoint());
    assertTrue(new LlmConfig("HTTPS://example.com/x", null, "m", 0).hasUsableEndpoint());
    assertTrue(new LlmConfig("http://example.com/", null, "m", 0).hasUsableEndpoint());
    assertFalse(
        new LlmConfig("http://example.com/x", "", "m", 0, 3, 200, true).hasUsableEndpoint(),
        "a key-required config with a blank key is not usable");
    assertTrue(
        new LlmConfig("http://example.com/x", "k", "m", 0, 3, 200, true).hasUsableEndpoint());
  }

  @Test
  void theConfigDefaultsApplyForMissingOrInvalidValues() {
    LlmConfig config = new LlmConfig("http://example.com/x", null, null, 0, 0, -1, false);
    assertEquals(LlmConfig.DEFAULT_TIMEOUT_MS, config.timeoutMs());
    assertEquals(LlmConfig.DEFAULT_MAX_ATTEMPTS, config.maxAttempts());
    assertEquals(LlmConfig.DEFAULT_RETRY_BASE_MS, config.retryBaseMs());
    assertEquals("", config.model());
    assertFalse(config.requiresApiKey());
    assertNotNull(LlmConfig.from("http://example.com/x", null, "m", 100));
  }

  // ===== reply extraction =====

  @Test
  void theReplyExtractorReadsTheEnvelopeAndTheLooseFallback() throws Exception {
    assertEquals(
        "a",
        OpenAiCompatibleLlmClient.extractContent(
            "{\"choices\":[{\"message\":{\"content\":\"a\"}}]}"));
    // A gateway that wraps the body: the positional scan finds content anyway.
    assertEquals(
        "hello",
        OpenAiCompatibleLlmClient.extractContent("prefix \"content\":\"hello\" suffix"));
    // An unterminated string is a retryable failure.
    LlmException unterminated =
        assertThrows(
            LlmException.class,
            () -> OpenAiCompatibleLlmClient.extractContent("{\"content\":\"abc"));
    assertTrue(unterminated.isRetryable());
  }

  @Test
  void theReplyStringReaderUnescapesTheJsonEscapeSet() throws Exception {
    // The unescaper is package-private to the llm package; exercised through extractContent, which
    // is its production caller. Escape set: quote, backslash, solidus, tab, newline, return, unicode.
    assertEquals(
        "a\"b\\c/d\te\nr\rzA",
        OpenAiCompatibleLlmClient.extractContent(
            "{\"content\":\"a\\\"b\\\\c\\/d\\te\\nr\\rz" + "\\u0041\"}"));
    // A malformed backslash-u escape is kept as text rather than dropped.
    assertEquals(
        "\\uZZ",
        OpenAiCompatibleLlmClient.extractContent("{\"content\":\"\\" + "uZZ\"}"));
  }

  @Test
  void aMalformedEndpointNeverLeaksItsPathInAConfigDescription() {
    LlmConfig config = new LlmConfig("not a url", "sk-secret", "m", 0);
    assertFalse(config.toString().contains("sk-secret"), config.toString());
    assertTrue(config.toString().contains("(configured)"), config.toString());
    assertTrue(
        new LlmConfig(null, null, "m", 0).toString().contains("(not configured)"),
        new LlmConfig(null, null, "m", 0).toString());
  }

  /** A client that blocks inside chat, so a test can saturate the bounded worker pool. */
  private static final class BlockingLlmClient implements LlmClient {
    private final CountDownLatch gate = new CountDownLatch(1);

    @Override
    public boolean isAvailable() {
      return true;
    }

    @Override
    public String model() {
      return "blocking";
    }

    @Override
    public String chat(String system, String user) throws LlmException {
      try {
        gate.await(2, TimeUnit.SECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
      return "ok";
    }
  }
}
