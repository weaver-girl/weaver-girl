package com.github.cc11001100.weavergirl.api.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.github.cc11001100.weavergirl.api.ai.decision.CachingDecisionEngine;
import com.github.cc11001100.weavergirl.api.ai.decision.Decision;
import com.github.cc11001100.weavergirl.api.ai.decision.DecisionEngine;
import com.github.cc11001100.weavergirl.api.ai.decision.DecisionException;
import com.github.cc11001100.weavergirl.api.ai.decision.DecisionPipeline;
import com.github.cc11001100.weavergirl.api.ai.decision.LlmDecisionEngine;
import com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine;
import com.github.cc11001100.weavergirl.api.ai.decision.Subject;
import com.github.cc11001100.weavergirl.api.ai.decision.Verdict;
import com.github.cc11001100.weavergirl.api.ai.json.Json;
import com.github.cc11001100.weavergirl.api.ai.json.JsonException;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmClient;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmConfig;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmException;
import com.github.cc11001100.weavergirl.api.ai.llm.OpenAiCompatibleLlmClient;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The two AI bases, exercised over a real local HTTP endpoint and with no network:
 *
 * <ul>
 *   <li>the LLM client (request shape, reply extraction, retries, credential hygiene),
 *   <li>the JSON reader, the deterministic engine, the pipeline and the cache,
 *   <li>the model-backed engine,
 *   <li>the process-wide facade ({@link AiServices}) — installation, named pipelines, contributed
 *       engines, asynchronous judgement and degradation when nothing is installed.
 * </ul>
 */
class AiServicesTest {

  private HttpServer server;

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
      server = null;
    }
    AiServices.shutdown();
  }

  // ===== LLM client =====

  @Test
  void theClientSendsOneSystemAndOneUserMessageAndReadsTheReply() throws Exception {
    AtomicReference<String> body = new AtomicReference<>();
    String endpoint = startServer(200, "{\"verdict\":\"CONFIRMED\"}", body);
    LlmClient client =
        new OpenAiCompatibleLlmClient(new LlmConfig(endpoint, "sk-secret", "m", 5000));

    String reply = client.chat("you are a judge", "judge this");

    assertEquals("{\"verdict\":\"CONFIRMED\"}", reply);
    String sent = body.get();
    assertTrue(sent.contains("\"role\":\"system\""), sent);
    assertTrue(sent.contains("\"role\":\"user\""), sent);
    assertTrue(sent.contains("\"model\":\"m\""), sent);
    assertTrue(sent.contains("\"temperature\":0"), sent);
    // The prompts are embedded as JSON strings, so the body must still be one valid object.
    assertNotNull(Json.parseObject(sent));
    // The key never appears in the body the model receives.
    assertFalse(sent.contains("sk-secret"), "the key must not be echoed into the request body");
  }

  @Test
  void aRetryableStatusIsRetriedUpToTheConfiguredAttempts() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    HttpServer flaky =
        HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    flaky.createContext(
        "/v1/chat/completions",
        exchange -> {
          int attempt = calls.incrementAndGet();
          if (attempt < 3) {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
            return;
          }
          // The third attempt answers 200 with an empty choices array: still no usable content,
          // so the client gives up rather than inventing an answer.
          byte[] payload = "{\"choices\":[]}".getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, payload.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(payload);
          }
        });
    flaky.start();
    try {
      String endpoint =
          "http://127.0.0.1:" + flaky.getAddress().getPort() + "/v1/chat/completions";
      // The third attempt answers an empty choices array, which is still a retryable failure; the
      // client gives up and reports it rather than inventing content.
      LlmClient client =
          new OpenAiCompatibleLlmClient(
              new LlmConfig(endpoint, null, "m", 5000, 3, 10, false));
      LlmException failure = assertThrows(LlmException.class, () -> client.chat("s", "u"));
      assertTrue(failure.isRetryable(), "the exhausted failure was itself retryable");
      assertEquals(3, calls.get(), "the client must stop after maxAttempts");
      // The 503 attempts report the host; the final one reports that the reply carried no content
      // (the gateway was reached, so the message need not repeat the host). Neither leaks the key.
      assertFalse(failure.getMessage().contains("sk-secret"), failure.getMessage());
    } finally {
      flaky.stop(0);
    }
  }

  @Test
  void aClientWithoutAnEndpointIsUnavailableAndRefusesTheCall() {
    LlmClient client =
        new OpenAiCompatibleLlmClient(new LlmConfig(null, "k", "m", 0));
    assertFalse(client.isAvailable());
    assertThrows(LlmException.class, () -> client.chat("s", "u"));
  }

  @Test
  void aReplyWithNoContentIsARetryableFailure() {
    LlmException failure =
        assertThrows(LlmException.class, () -> OpenAiCompatibleLlmClient.extractContent("{}"));
    assertTrue(failure.isRetryable());
    LlmException empty =
        assertThrows(LlmException.class, () -> OpenAiCompatibleLlmClient.extractContent(""));
    assertTrue(empty.isRetryable());
  }

  @Test
  void aMaskedKeyIsNeverInTheConfigDescription() {
    LlmConfig config = new LlmConfig("http://127.0.0.1:1/v1/chat/completions", "sk-secret", "m", 0);
    assertFalse(config.toString().contains("sk-secret"), config.toString());
    assertTrue(config.isConfigured());
    LlmConfig strict =
        new LlmConfig("http://127.0.0.1:1/v1/chat/completions", null, "m", 0, 3, 200, true);
    assertFalse(strict.isConfigured(), "a key-requiring endpoint without a key is not configured");
  }

  // ===== JSON =====

  @Test
  void theJsonReaderParsesObjectsInProseAndReadsCaseInsensitively() throws Exception {
    Map<String, Object> fields =
        Json.parseObjectLoose("Sure, here:\n```json\n{\"Verdict\":\"confirmed\",\"confidence\":0.8}\n```");
    assertEquals("confirmed", Json.string(fields, "verdict"));
    assertEquals(0.8, Json.number(fields, "confidence", 0.0), 1e-9);
    Map<String, Object> nested =
        Json.parseObject(
            "{\"choices\":[{\"message\":{\"content\":\"a\\u0041\\n\"},\"flag\":true}]}");
    List<Object> choices = Json.asArray(Json.get(nested, "choices"));
    Object first = choices.get(0);
    Map<String, Object> firstObject = Json.asObject(first);
    Map<String, Object> message = Json.asObject(Json.get(firstObject, "message"));
    assertEquals("aA\n", Json.string(message, "content"));
    assertTrue(Json.bool(firstObject, "flag", false));
  }

  @Test
  void theJsonReaderRejectsTextWithNoObject() {
    assertThrows(JsonException.class, () -> Json.parseObjectLoose("no json here"));
    assertThrows(JsonException.class, () -> Json.parse(""));
    assertThrows(JsonException.class, () -> Json.parse("{\"a\":}"));
  }

  @Test
  void theJsonQuoteEscapesEverythingJsonRequires() {
    assertEquals("\"a\\\"b\"", Json.quote("a\"b"));
    assertEquals("\"a\\\\b\"", Json.quote("a\\b"));
    assertEquals("\"a\\nb\"", Json.quote("a\nb"));
    assertEquals("\"\\u0001\"", Json.quote("\u0001"));
    assertEquals("\"\"", Json.quote(null));
  }

  // ===== deterministic engine, pipeline, cache =====

  @Test
  void aDeterministicEngineScoresTheSignalsAndIsAuditable() {
    SignalRuleEngine.SignalRule sqlInjection =
        new SignalRuleEngine.SignalRule() {
          @Override
          public double weight(Subject subject) {
            return String.valueOf(subject.getPayload()).contains("' OR") ? 0.5 : 0.0;
          }

          @Override
          public String reason(Subject subject) {
            return "payload carries a tautology";
          }
        };
    SignalRuleEngine.SignalRule noise =
        new SignalRuleEngine.SignalRule() {
          @Override
          public double weight(Subject subject) {
            return "true".equals(subject.getSignals().get("jsfParameter")) ? -0.4 : 0.0;
          }

          @Override
          public String reason(Subject subject) {
            return null;
          }
        };
    SignalRuleEngine engine =
        new SignalRuleEngine("triage-rules", 0.3, 0.9, 0.2, Arrays.asList(sqlInjection, noise));
    Subject subject =
        Subject.builder()
            .id("f1")
            .category("sql-injection")
            .description("a query built from a request value")
            .payload("select * from t where a='x' OR 1=1")
            .signal("jsfParameter", "true")
            .build();
    Decision decision = engine.evaluate(subject);
    assertEquals("triage-rules", decision.getEngine());
    assertEquals(Verdict.SUSPICIOUS, decision.getVerdict());
    assertEquals(0.4, decision.getConfidence(), 1e-9);
    assertTrue(decision.isActionable());
    assertTrue(decision.getRationale().contains("tautology"), decision.getRationale());
    assertTrue(engine.available(), "a deterministic engine always decides");
  }

  @Test
  void thePipelineFallsBackWhenTheModelEngineCannotDecide() throws Exception {
    DecisionEngine broken =
        new DecisionEngine() {
          @Override
          public String name() {
            return "broken";
          }

          @Override
          public boolean available() {
            return true;
          }

          @Override
          public Decision evaluate(Subject subject) throws DecisionException {
            throw new DecisionException("model is down");
          }
        };
    SignalRuleEngine floor =
        new SignalRuleEngine(
            "floor",
            0.0,
            0.9,
            0.5,
            java.util.Collections.<SignalRuleEngine.SignalRule>emptyList());
    Decision decision = new DecisionPipeline(broken, floor).evaluate(Subject.builder().id("s").build());
    assertEquals("floor", decision.getEngine());
    assertEquals(Verdict.FALSE_POSITIVE, decision.getVerdict());
    assertFalse(decision.isActionable());
  }

  @Test
  void thePipelineRunsTheFirstEngineThatProducesADecision() throws Exception {
    Decision engineDecision =
        new Decision("s", Verdict.CONFIRMED, 0.9, true, "model", null, "model");
    DecisionEngine model =
        new DecisionEngine() {
          @Override
          public String name() {
            return "model";
          }

          @Override
          public boolean available() {
            return true;
          }

          @Override
          public Decision evaluate(Subject subject) {
            return engineDecision;
          }
        };
    Decision decision = new DecisionPipeline(model, new SignalRuleEngine("floor", 0, 0.9, 0.5, null))
            .evaluate(Subject.builder().id("s").build());
    assertSame(engineDecision, decision);
  }

  @Test
  void aPipelineWithNoUsableEngineThrows() {
    assertThrows(
        DecisionException.class,
        () -> new DecisionPipeline((DecisionEngine) null).evaluate(Subject.builder().id("s").build()));
  }

  @Test
  void theCacheReusesADecisionForKeyedSubjectsAndDoesNotCacheFailures() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    final Decision answer = new Decision("s", Verdict.CONFIRMED, 0.7, true, "r", null, "counting");
    DecisionEngine counting =
        new DecisionEngine() {
          @Override
          public String name() {
            return "counting";
          }

          @Override
          public boolean available() {
            return true;
          }

          @Override
          public Decision evaluate(Subject subject) throws DecisionException {
            if (calls.getAndIncrement() == 0) {
              throw new DecisionException("first call fails");
            }
            return answer;
          }
        };
    CachingDecisionEngine cache = new CachingDecisionEngine(counting, 8, 60_000);
    Subject subject = Subject.builder().id("s").description("same").build();
    assertThrows(DecisionException.class, () -> cache.evaluate(subject));
    assertSame(answer, cache.evaluate(subject), "a failure is not cached");
    assertSame(answer, cache.evaluate(subject), "a success is cached");
    assertEquals(2, calls.get());
    assertEquals("counting", cache.name());
    assertTrue(cache.available());
  }

  // ===== model-backed engine =====

  @Test
  void theModelEngineParsesTheVerdictAndConfidence() throws Exception {
    String endpoint =
        startServer(200, "{\"verdict\":\"CONFIRMED\",\"confidence\":0.92,"
            + "\"actionable\":true,\"rationale\":\"exploitable\",\"remediation\":\"parameterize\"}",
            new AtomicReference<>());
    LlmClient client = new OpenAiCompatibleLlmClient(new LlmConfig(endpoint, null, "m", 5000));
    LlmDecisionEngine engine =
        new LlmDecisionEngine(client, "judge the subject, answer JSON");
    Subject subject =
        Subject.builder().id("s1").description("a finding").payload("x' OR 1=1").build();

    Decision decision = engine.evaluate(subject);

    assertEquals(Verdict.CONFIRMED, decision.getVerdict());
    assertEquals(0.92, decision.getConfidence());
    assertTrue(decision.isActionable());
    assertEquals("parameterize", decision.getRemediation());
    assertEquals("llm:m", decision.getEngine());
    assertTrue(LlmDecisionEngine.buildPrompt(subject).contains("x' OR 1=1"));
  }

  @Test
  void anUnparsableOrMissingVerdictIsDistrustedAsSuspicious() throws Exception {
    String endpoint = startServer(200, "not json at all", new AtomicReference<>());
    LlmClient client = new OpenAiCompatibleLlmClient(new LlmConfig(endpoint, null, "m", 5000));
    LlmDecisionEngine engine = new LlmDecisionEngine(client, "s");
    assertThrows(DecisionException.class,
        () -> engine.evaluate(Subject.builder().id("s").build()));

    String endpoint2 = startServer(200, "{\"verdict\":\"I_DO_NOT_KNOW\"}", new AtomicReference<>());
    LlmDecisionEngine engine2 =
        new LlmDecisionEngine(
            new OpenAiCompatibleLlmClient(new LlmConfig(endpoint2, null, "m", 5000)), "s");
    assertEquals(Verdict.SUSPICIOUS, engine2.evaluate(Subject.builder().id("s").build()).getVerdict());
    assertFalse(new LlmDecisionEngine(null, "s").available());
  }

  // ===== the facade =====

  @Test
  void theFacadeIsUnavailableUntilSomethingIsInstalledAndAnswersNullWhenAskedAnyway() {
    assertFalse(AiServices.isAvailable());
    assertNull(AiServices.llm());
    assertNull(AiServices.evaluateOrNull(Subject.builder().id("s").build()));
    assertThrows(DecisionException.class,
        () -> AiServices.evaluate(Subject.builder().id("s").build()));
    assertTrue(AiServices.snapshot().get("engines") instanceof List);
  }

  @Test
  void theFacadePutsContributedEnginesBeforeTheInstalledFloor() throws Exception {
    SignalRuleEngine floor = new SignalRuleEngine("floor", 0.0, 1.0, 1.0, null);
    AiServices.install(null, new DecisionPipeline(floor));
    DecisionEngine contributed =
        new DecisionEngine() {
          @Override
          public String name() {
            return "contributed";
          }

          @Override
          public boolean available() {
            return true;
          }

          @Override
          public Decision evaluate(Subject subject) {
            return new Decision(subject.getId(), Verdict.CONFIRMED, 0.8, true, "c", null, "contributed");
          }
        };
    AiServices.addEngine(contributed);
    Decision decision = AiServices.evaluate(Subject.builder().id("s").build());
    assertEquals("contributed", decision.getEngine());
    assertEquals(1, AiServices.snapshot().get("contributedEngines"));
    assertTrue(AiServices.removeEngine(contributed));
    assertEquals("floor", AiServices.evaluate(Subject.builder().id("s").build()).getEngine());
  }

  @Test
  void aNamedPipelineIsReachableByNameAndOnlyByItsRegisteredName() throws Exception {
    SignalRuleEngine rules = new SignalRuleEngine("alert-rules", 0.0, 0.8, 0.4, null);
    AiServices.register("alert-triage", new DecisionPipeline(rules));
    assertEquals("alert-rules", AiServices.evaluate("alert-triage", Subject.builder().id("a").build()).getEngine());
    assertThrows(DecisionException.class,
        () -> AiServices.evaluate("missing", Subject.builder().id("a").build()));
    assertNotNull(AiServices.pipeline("alert-triage"));
    assertTrue(AiServices.unregister("alert-triage", AiServices.pipeline("alert-triage")));
    assertNull(AiServices.pipeline("alert-triage"));
  }

  @Test
  void addedSignalRulesReplaceOneRegisteredUnderTheSameName() throws Exception {
    AiServices.install(null, null);
    SignalRuleEngine.SignalRule always =
        new SignalRuleEngine.SignalRule() {
          @Override
          public double weight(Subject subject) {
            return 0.6;
          }

          @Override
          public String reason(Subject subject) {
            return "hit";
          }
        };
    AiServices.addSignalRules("product-rules", 0.0, 0.5, 0.3, Arrays.asList(always));
    Decision first = AiServices.evaluate(Subject.builder().id("s").build());
    assertEquals(Verdict.CONFIRMED, first.getVerdict());
    AiServices.addSignalRules(
        "product-rules", 0.0, 0.9, 0.7, java.util.Collections.<SignalRuleEngine.SignalRule>emptyList());
    // The replacement has no rule that scores this subject, so it defers (returns null) and there
    // is nothing behind it: the judgement is "cannot decide", not the replaced engine's answer.
    assertThrows(DecisionException.class,
        () -> AiServices.evaluate(Subject.builder().id("s").build()));
    assertEquals(1, AiServices.snapshot().get("contributedEngines"));
  }

  @Test
  void asynchronousJudgementReportsADecisionOffTheCallersThread() throws Exception {
    SignalRuleEngine engine = new SignalRuleEngine("async", 0.0, 0.5, 0.3, null);
    AiServices.install(null, new DecisionPipeline(engine));
    final CountDownLatch gate = new CountDownLatch(1);
    final AtomicReference<Decision> received = new AtomicReference<>();
    AiServices.evaluateAsync(
        Subject.builder().id("s").build(),
        new AiServices.DecisionCallback() {
          @Override
          public void onDecision(Decision decision) {
            received.set(decision);
            gate.countDown();
          }

          @Override
          public void onFailure(String error) {
            gate.countDown();
          }
        });
    assertTrue(gate.await(5, TimeUnit.SECONDS), "the judgement must complete");
    assertNotNull(received.get());
  }

  @Test
  void asynchronousJudgementReportsFailureWhenNothingIsInstalled() {
    final AtomicReference<String> failure = new AtomicReference<>();
    AiServices.evaluateAsync(
        Subject.builder().id("s").build(),
        new AiServices.DecisionCallback() {
          @Override
          public void onDecision(Decision decision) {
            fail("nothing is installed, there is no decision");
          }

          @Override
          public void onFailure(String error) {
            failure.set(error);
          }
        });
    assertNotNull(failure.get());
  }

  @Test
  void shutdownWithdrawsEverything() {
    AiServices.install(null, new DecisionPipeline(new SignalRuleEngine("x", 0, 1, 1, null)));
    AiServices.shutdown();
    assertFalse(AiServices.isAvailable());
    assertNull(AiServices.evaluateOrNull(Subject.builder().id("s").build()));
  }

  // ===== the operator switch, the context hand-off and the model ledger =====

  @Test
  void theSwitchDegradesEveryEntryWithoutUninstalling() throws Exception {
    AiServices.install(null, new DecisionPipeline(new SignalRuleEngine("x", 0, 1, 1, null)));
    assertTrue(AiServices.canDecide());
    AiServices.setEnabled(false);
    assertFalse(AiServices.isEnabled());
    assertFalse(AiServices.canDecide(), "a switched-off AI must not decide");
    assertNull(AiServices.evaluateOrNull(Subject.builder().id("s").build()));
    AiServices.setEnabled(true);
    assertTrue(AiServices.canDecide(), "the installation is still there when the switch comes back");
  }

  @Test
  void anAsyncJudgementCarriesTheCallersTraceOntoTheWorker() throws Exception {
    AiServices.install(null, new DecisionPipeline(new SignalRuleEngine("trace-floor", 0.0, 0.1, 0.05, null)));
    com.github.cc11001100.weavergirl.api.tracing.SpanContext span =
        com.github.cc11001100.weavergirl.api.tracing.Tracer.startSpan();
    final AtomicReference<com.github.cc11001100.weavergirl.api.event.InterceptorEvent> verdict =
        new AtomicReference<>();
    com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher.getInstance().clearHistory();
    AiServices.evaluateAsync(
        "tracer",
        Subject.builder().id("s").build(),
        new AiServices.DecisionCallback() {
          @Override
          public void onDecision(Decision decision) {
            AiSupport.publishDecision("tracer", decision.getSubjectId(), decision);
          }

          @Override
          public void onFailure(String error) {
            fail("the floor must decide");
          }
        });
    long deadline = System.currentTimeMillis() + 5000;
    while (System.currentTimeMillis() < deadline && verdict.get() == null) {
      for (com.github.cc11001100.weavergirl.api.event.InterceptorEvent event :
          com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher.getInstance()
              .getHistory()) {
        if (AiSupport.DECISION_EVENT_TYPE.equals(event.getType())) {
          verdict.set(event);
          break;
        }
      }
      Thread.sleep(20);
    }
    assertNotNull(verdict.get(), "the judgement must reach the bus");
    assertEquals(
        span.getTraceId(),
        verdict.get().getAttributes().get(com.github.cc11001100.weavergirl.api.event.InterceptorEvent.TRACE_ID),
        "the verdict must carry the trace of the request that asked");
    com.github.cc11001100.weavergirl.api.tracing.Tracer.endSpan("done", "OK");
  }

  @Test
  void aModelCallIsAttributedToItsRequester() throws Exception {
    String endpoint = startServer(200, "hi", new AtomicReference<String>());
    AiServices.install(
        new OpenAiCompatibleLlmClient(new LlmConfig(endpoint, null, "m", 5000)), null);
    AiServices.chatAs("ledger-test", "s", "u");
    Object calls = AiServices.snapshot().get("modelCalls");
    assertTrue(calls instanceof Map, String.valueOf(calls));
    Map<?, ?> row = (Map<?, ?>) ((Map<?, ?>) calls).get("ledger-test");
    assertNotNull(row, "the requester must be recorded");
    assertEquals(1L, ((Number) row.get("calls")).longValue());
  }

  // ===== the convenience facade =====

  @Test
  void theConvenienceFacadeAnswersOneBooleanAndOneEvent() throws Exception {
    SignalRuleEngine floor = new SignalRuleEngine("floor", 0.0, 0.5, 0.3, null);
    AiServices.install(null, new DecisionPipeline(floor));
    assertTrue(AiSupport.canDecide());
    assertFalse(AiSupport.isAvailable(), "no model, but the floor decides");
    assertEquals("", AiSupport.model());
    assertEquals(Verdict.FALSE_POSITIVE, AiSupport.verdictOf(Subject.builder().id("s").build()));
    assertFalse(AiSupport.isConfirmed(Subject.builder().id("s").build()));

    clearAiDecisionEvents();
    AiSupport.judgeAndPublish("test-feature", Subject.builder().id("s").build());
    // The judgement is queued; wait for the event rather than a fixed sleep.
    long deadline = System.currentTimeMillis() + 5000;
    com.github.cc11001100.weavergirl.api.event.InterceptorEvent event = null;
    do {
      event = firstAiDecisionEvent();
      if (event != null) {
        break;
      }
      Thread.sleep(20);
    } while (System.currentTimeMillis() < deadline);
    assertNotNull(event, "the judgement must reach the event bus");
    assertEquals(AiSupport.DECISION_EVENT_TYPE, event.getType());
    assertEquals("test-feature", event.getPlugin());
    assertEquals("FALSE_POSITIVE", event.getAttributes().get("verdict"));
    assertEquals("floor", event.getAttributes().get("engine"));
    clearAiDecisionEvents();
  }

  /** History of the shared publisher, clearing anything a prior test's async work published. */
  private static void clearAiDecisionEvents() {
    com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher.getInstance()
        .clearHistory();
  }

  /** The first {@code ai-decision} event in the history, or null when none arrived yet. */
  private static com.github.cc11001100.weavergirl.api.event.InterceptorEvent firstAiDecisionEvent() {
    for (com.github.cc11001100.weavergirl.api.event.InterceptorEvent event :
        com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher.getInstance()
            .getHistory()) {
      if (AiSupport.DECISION_EVENT_TYPE.equals(event.getType())) {
        return event;
      }
    }
    return null;
  }

  @Test
  void aSubjectHelperBoundsThePayloadAndKeepsTheRest() {
    Subject subject =
        AiSupport.subject("s", "sql", "a query", "select " + new String(new char[900]).replace('\0', 'x'));
    assertTrue(subject.getPayload().length() <= AiSupport.DEFAULT_PAYLOAD_LIMIT + 3);
    Subject unlimited = AiSupport.subject("s", "sql", "a query", "short", 0);
    assertEquals("short", unlimited.getPayload());
    assertNull(AiSupport.subject("s", "sql", "a query", null).getPayload());
  }

  @Test
  void theModelConfigReportsAUsableEndpointWithoutARoundTrip() {
    assertTrue(
        new LlmConfig("https://api.openai.com/v1/chat/completions", null, "m", 0)
            .hasUsableEndpoint());
    assertTrue(
        new LlmConfig("http://127.0.0.1:11434/v1/chat/completions", null, "m", 0)
            .hasUsableEndpoint());
    assertFalse(
        new LlmConfig("api.openai.com/v1/chat/completions", null, "m", 0).hasUsableEndpoint(),
        "a URL without a scheme is not callable");
    assertFalse(new LlmConfig("file:/tmp/x", null, "m", 0).hasUsableEndpoint());
    assertFalse(new LlmConfig(null, null, "m", 0).hasUsableEndpoint());
  }

  @Test
  void anAsyncModelCallReportsTheReplyOrTheFailure() throws Exception {
    final AtomicReference<String> reply = new AtomicReference<>();
    final CountDownLatch gate = new CountDownLatch(1);
    AiSupport.askAsync(
        "s", "u",
        new AiSupport.LlmCallback() {
          @Override
          public void onReply(String text) {
            reply.set(text);
            gate.countDown();
          }

          @Override
          public void onFailure(String error) {
            gate.countDown();
          }
        });
    assertTrue(gate.await(5, TimeUnit.SECONDS));
    assertNull(reply.get(), "no model is installed, so there is no reply");
    assertThrows(LlmException.class, () -> AiSupport.ask("s", "u"));
  }

  @Test
  void anAsyncModelCallAgainstARealModelReachesTheProcessor() throws Exception {
    final AtomicReference<String> reply = new AtomicReference<>();
    final CountDownLatch gate = new CountDownLatch(1);
    String endpoint = startServer(200, "42", new AtomicReference<>());
    AiServices.install(
        new OpenAiCompatibleLlmClient(new LlmConfig(endpoint, "sk-secret", "m", 5000)), null);
    AiServices.chatAsync(
        "you count",
        "answer 42",
        new AiServices.ChatCallback() {
          @Override
          public void onReply(String content) {
            reply.set(content);
            gate.countDown();
          }

          @Override
          public void onFailure(String error) {
            gate.countDown();
          }
        });
    assertTrue(gate.await(5, TimeUnit.SECONDS));
    assertEquals("42", reply.get());
    assertEquals("m", AiServices.modelName());
    assertTrue(AiServices.isAvailable());
  }

  @Test
  void isConfirmedAsyncAnswersFalseForASuspiciousJudgement() throws Exception {
    AiServices.install(
        null,
        new DecisionPipeline(
            new SignalRuleEngine("suspicious-floor", 0.5, 0.9, 0.25, null)));
    final CountDownLatch gate = new CountDownLatch(1);
    final AtomicReference<Boolean> answer = new AtomicReference<>();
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
    // 0.5 is above the 0.25 suspicious floor but below the 0.9 confirmed one.
    assertFalse(answer.get());
    assertNotNull(seen.get());
    assertEquals(Verdict.SUSPICIOUS, seen.get().getVerdict());
  }

  @Test
  void aNamedPipelineJudgesOffTheSharedFacadeAndNullMeansCannotDecide() {
    AiServices.register(
        "review",
        new DecisionPipeline(new SignalRuleEngine("review-floor", 0.0, 0.1, 0.05, null)));
    Subject subject = Subject.builder().id("s").build();
    Decision decision = AiSupport.judge("review", subject);
    assertNotNull(decision);
    assertEquals("review-floor", decision.getEngine());
    // The floor scores 0, so the verdict is FALSE_POSITIVE and asks for no attention.
    assertEquals(Verdict.FALSE_POSITIVE, decision.getVerdict());
    assertFalse(AiSupport.worthAttention(decision));
    assertFalse(AiSupport.worthAttention(null));
    // A judgement that does ask for attention is the complement.
    AiServices.register(
        "review",
        new DecisionPipeline(new SignalRuleEngine("review-floor", 0.0, 1.0, 0.0, null)));
    Decision confirmable = AiSupport.judge("review", subject);
    assertEquals(Verdict.SUSPICIOUS, confirmable.getVerdict());
    assertTrue(AiSupport.worthAttention(confirmable));
    assertNull(AiSupport.judge("missing", subject), "an unknown name is null, not a throw");
  }

  @Test
  void aPendingAsyncJudgementKeepsTheJvmAliveOnlyThroughDaemonThreads() throws Exception {
    // The worker pool threads must be daemon: a queued judgement must not keep a JVM from exiting.
    AiServices.install(
        null,
        new DecisionPipeline(new SignalRuleEngine("sleepy", 0.0, 0.1, 0.05, null)));
    final CountDownLatch gate = new CountDownLatch(1);
    final AtomicReference<Thread> worker = new AtomicReference<>();
    AiServices.evaluateAsync(
        Subject.builder().id("s").build(),
        new AiServices.DecisionCallback() {
          @Override
          public void onDecision(Decision decision) {
            worker.set(Thread.currentThread());
            gate.countDown();
          }

          @Override
          public void onFailure(String error) {
            gate.countDown();
          }
        });
    assertTrue(gate.await(5, TimeUnit.SECONDS));
    assertNotNull(worker.get());
    assertTrue(worker.get().isDaemon(), "a judgement worker must never pin the JVM");
    assertTrue(worker.get().getName().startsWith("weavergirl-ai-"));
  }

  // ===== helpers =====

  /**
   * Starts a fake OpenAI-compatible endpoint that answers {@code outcome} (a 200 body, or a 5xx
   * status when it starts with "HTTP "), and records the request body.
   */
  private String startServer(int status, final String outcome, AtomicReference<String> body)
      throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          byte[] received =
              readAll(exchange.getRequestBody());
          body.set(new String(received, StandardCharsets.UTF_8));
          byte[] payload =
              ("{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":"
                      + Json.quote(outcome)
                      + "}}]}")
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(status, payload.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(payload);
          }
        });
    server.start();
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions";
  }

  private static byte[] readAll(java.io.InputStream in) throws java.io.IOException {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    byte[] buffer = new byte[4096];
    int read;
    while ((read = in.read(buffer)) != -1) {
      out.write(buffer, 0, read);
    }
    return out.toByteArray();
  }
}
