package com.github.cc11001100.weavergirl.api.ai.decision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.ai.json.Json;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmClient;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmConfig;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmException;
import com.github.cc11001100.weavergirl.api.ai.llm.OpenAiCompatibleLlmClient;
import com.sun.net.httpserver.HttpServer;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The decision half of the AI base: the value types' contracts, pipeline composition, the cache
 * decorator's bound/expiry behaviour, and the model-backed engine's reply parsing, including the
 * shapes a model gets wrong.
 */
class DecisionModelTest {

  private HttpServer server;

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
      server = null;
    }
  }

  // ===== value types =====

  @Test
  void aDecisionClampsConfidenceAndDefaultsTheVerdict() {
    Decision decision = new Decision("s", null, -1.0, false, null, null, "e");
    assertEquals(Verdict.SUSPICIOUS, decision.getVerdict(), "a null verdict is SUSPICIOUS");
    assertEquals(0.0, decision.getConfidence());
    assertEquals(1.0, new Decision("s", Verdict.CONFIRMED, 2.0, true, null, null, "e")
        .getConfidence());
    assertEquals(0.5, new Decision("s", Verdict.CONFIRMED, 0.5, true, null, null, "e")
        .getConfidence());
    String render = decision.toString();
    assertTrue(render.contains("SUSPICIOUS"));
    assertTrue(render.contains("engine=e"));
  }

  @Test
  void aSubjectKeepsItsSignalsInInsertionOrderAndCopiesThem() {
    Subject.Builder builder =
        Subject.builder().id("s").signal("b", "2").signal("a", "1");
    Map<String, Object> extra = new java.util.LinkedHashMap<>();
    extra.put("c", 3);
    builder.signals(extra);
    Subject subject = builder.build();
    assertEquals(Arrays.asList("c"), new java.util.ArrayList<>(subject.getSignals().keySet()));
    // The builder's map is copied: mutating the source leaves the subject untouched.
    extra.put("d", 4);
    assertEquals(Arrays.asList("c"), new java.util.ArrayList<>(subject.getSignals().keySet()));
    assertEquals("s", subject.getId());
    assertNull(subject.getCategory());
  }

  @Test
  void aBareSubjectHasNoSignalsButNeverANullMap() {
    Subject subject = Subject.builder().build();
    assertNotNull(subject.getSignals());
    assertTrue(subject.getSignals().isEmpty());
  }

  // ===== pipelines =====

  @Test
  void aVarargsPipelineRunsInOrderAndTheFirstAnswerWins() throws Exception {
    DecisionEngine first =
        new DecisionEngine() {
          @Override
          public String name() {
            return "first";
          }

          @Override
          public boolean available() {
            return true;
          }

          @Override
          public Decision evaluate(Subject subject) {
            return new Decision("s", Verdict.CONFIRMED, 1.0, true, "f", null, "first");
          }
        };
    DecisionEngine silent =
        new DecisionEngine() {
          @Override
          public String name() {
            return "silent";
          }

          @Override
          public boolean available() {
            return true;
          }

          @Override
          public Decision evaluate(Subject subject) {
            return null;
          }
        };
    DecisionPipeline pipeline = new DecisionPipeline(first, silent);
    assertEquals(2, pipeline.engines().size());
    assertEquals("first", pipeline.evaluate(Subject.builder().id("s").build()).getEngine());
  }

  @Test
  void anUnavailableEngineIsSkipped() throws Exception {
    DecisionEngine offline =
        new DecisionEngine() {
          @Override
          public String name() {
            return "offline";
          }

          @Override
          public boolean available() {
            return false;
          }

          @Override
          public Decision evaluate(Subject subject) {
            throw new AssertionError("an unavailable engine must not be called");
          }
        };
    Decision decision =
        new DecisionPipeline(offline, new SignalRuleEngine("floor", 0.0, 0.1, 0.05, null))
            .evaluate(Subject.builder().id("s").build());
    assertEquals("floor", decision.getEngine());
  }

  @Test
  void anExtraEngineIsPrependedAndANullExtraIsIgnored() throws Exception {
    DecisionEngine extra =
        new DecisionEngine() {
          @Override
          public String name() {
            return "extra";
          }

          @Override
          public boolean available() {
            return true;
          }

          @Override
          public Decision evaluate(Subject subject) {
            return new Decision("s", Verdict.CONFIRMED, 0.9, true, "x", null, "extra");
          }
        };
    DecisionPipeline base = new DecisionPipeline(new SignalRuleEngine("floor", 0.0, 1.0, 2.0, null));
    DecisionPipeline composed = base.withExtraEngine(extra);
    assertEquals("extra", composed.evaluate(Subject.builder().id("s").build()).getEngine());
    assertEquals(Arrays.asList("extra", "floor"), engineNames(composed));
    assertSame(base, base.withExtraEngine(null));
    assertEquals(1, base.engines().size());
  }

  @Test
  void aNullSubjectIsRefusedAndAnEmptyPipelineCannotDecide() {
    assertThrows(DecisionException.class, () -> new DecisionPipeline().evaluate(null));
    assertThrows(
        DecisionException.class,
        () -> new DecisionPipeline().evaluate(Subject.builder().id("s").build()));
  }

  @Test
  void aRuntimeEngineBugFallsThroughAndTheFloorStillDecides() throws Exception {
    DecisionEngine buggy =
        new DecisionEngine() {
          @Override
          public String name() {
            return "buggy";
          }

          @Override
          public boolean available() {
            return true;
          }

          @Override
          public Decision evaluate(Subject subject) {
            throw new IllegalStateException("engine bug");
          }
        };
    Decision decision =
        new DecisionPipeline(buggy, new SignalRuleEngine("floor", 0.0, 0.1, 0.05, null))
            .evaluate(Subject.builder().id("s").build());
    assertEquals("floor", decision.getEngine());
  }

  // ===== the rule engine =====

  @Test
  void theRuleEngineScoresPositivesAndNegativesAndBuildsAReason() {
    SignalRuleEngine.SignalRule positive =
        new SignalRuleEngine.SignalRule() {
          @Override
          public double weight(Subject subject) {
            return 0.7;
          }

          @Override
          public String reason(Subject subject) {
            return null;
          }
        };
    SignalRuleEngine.SignalRule penalty =
        new SignalRuleEngine.SignalRule() {
          @Override
          public double weight(Subject subject) {
            return -0.4;
          }

          @Override
          public String reason(Subject subject) {
            return "known benign pattern";
          }
        };
    SignalRuleEngine engine =
        new SignalRuleEngine("rules", 0.0, 0.5, 0.2, Arrays.asList(positive, penalty));
    Decision decision = engine.evaluate(Subject.builder().id("s").build());
    assertEquals(Verdict.SUSPICIOUS, decision.getVerdict());
    assertTrue(decision.getRationale().contains("known benign pattern"), decision.getRationale());
    assertTrue(decision.isActionable());
  }

  @Test
  void anEmptyRuleSetIsAFalsePositiveAndDefersOnlyWhenAsked() {
    SignalRuleEngine deciding =
        new SignalRuleEngine("empty", 0.0, 0.5, 0.2, null);
    Decision decision = deciding.evaluate(Subject.builder().id("s").build());
    assertEquals(Verdict.FALSE_POSITIVE, decision.getVerdict());
    assertEquals("no signal fired", decision.getRationale());
    assertFalse(decision.isActionable());
    assertTrue(deciding.available());
    assertEquals("empty", deciding.name());

    SignalRuleEngine deferring = new SignalRuleEngine("deferring", 0.0, 0.5, 0.2, null, true);
    assertNull(deferring.evaluate(Subject.builder().id("s").build()));
  }

  // ===== the cache =====

  @Test
  void theCacheServesAHitAndEvictsTheLeastRecentlyUsed() throws Exception {
    int maxEntries = 2;
    final java.util.concurrent.atomic.AtomicInteger calls =
        new java.util.concurrent.atomic.AtomicInteger();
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
          public Decision evaluate(Subject subject) {
            calls.incrementAndGet();
            return new Decision(subject.getId(), Verdict.CONFIRMED, 0.5, true, "r", null, "c");
          }
        };
    CachingDecisionEngine cache = new CachingDecisionEngine(counting, maxEntries, 60_000);
    cache.evaluate(Subject.builder().id("a").build());
    cache.evaluate(Subject.builder().id("b").build());
    cache.evaluate(Subject.builder().id("a").build());
    assertEquals(2, calls.get(), "the second visit to a is a hit");
    cache.evaluate(Subject.builder().id("c").build());
    // b was the least recently used, so it is the one evicted.
    cache.evaluate(Subject.builder().id("b").build());
    assertEquals(4, calls.get());
  }

  @Test
  void theCacheExpiresAnEntryAfterItsTtl() throws Exception {
    final java.util.concurrent.atomic.AtomicInteger calls =
        new java.util.concurrent.atomic.AtomicInteger();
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
          public Decision evaluate(Subject subject) {
            calls.incrementAndGet();
            return new Decision(subject.getId(), Verdict.CONFIRMED, 0.5, true, "r", null, "c");
          }
        };
    CachingDecisionEngine cache = new CachingDecisionEngine(counting, 8, 1);
    Subject subject = Subject.builder().id("a").build();
    cache.evaluate(subject);
    Thread.sleep(5);
    cache.evaluate(subject);
    assertEquals(2, calls.get(), "a one-millisecond TTL expires before the second visit");
  }

  @Test
  void theCacheDefaultsItsBoundAndTtl() {
    DecisionEngine floor = new SignalRuleEngine("floor", 0.0, 0.1, 0.05, null);
    CachingDecisionEngine cache = new CachingDecisionEngine(floor, 0, 0);
    assertEquals("floor", cache.name());
    assertTrue(cache.available());
    assertThrows(IllegalArgumentException.class, () -> new CachingDecisionEngine(null, 8, 1000));
  }

  @Test
  void theCacheFingerprintIncludesEveryFieldARuleCouldRead() throws Exception {
    Subject sameTextDifferentId =
        Subject.builder().id("a").category("c").description("d").payload("p").build();
    Decision decision =
        new CachingDecisionEngine(
                new SignalRuleEngine("floor", 0.0, 0.1, 0.05, null), 8, 60_000)
            .evaluate(sameTextDifferentId);
    assertNotNull(decision);
    // Two subjects that differ only in signals must not share a cache entry.
    java.lang.reflect.Method fingerprint =
        CachingDecisionEngine.class.getDeclaredMethod("fingerprint", Subject.class);
    fingerprint.setAccessible(true);
    Subject one = Subject.builder().id("s").signal("k", "1").build();
    Subject two = Subject.builder().id("s").signal("k", "2").build();
    String first = (String) fingerprint.invoke(null, one);
    String second = (String) fingerprint.invoke(null, two);
    assertTrue(first.contains("k=1"), first);
    assertFalse(first.equals(second));
  }

  // ===== the model-backed engine =====

  @Test
  void theModelEngineUsesTheConfiguredNameOrDerivesItFromTheModel() {
    assertEquals("custom", new LlmDecisionEngine(null, "s", " custom ").name());
    assertEquals("llm:?", new LlmDecisionEngine(null, "s").name());
    LlmClient named =
        new LlmClient() {
          @Override
          public boolean isAvailable() {
            return true;
          }

          @Override
          public String model() {
            return "m";
          }

          @Override
          public String chat(String system, String user) {
            return "";
          }
        };
    assertEquals("llm:m", new LlmDecisionEngine(named, "s").name());
  }

  @Test
  void anUnavailableModelEngineThrowsTheConfiguredStateAndANullSubjectIsRefused() {
    LlmDecisionEngine engine = new LlmDecisionEngine(null, "s");
    assertFalse(engine.available());
    assertThrows(DecisionException.class, () -> engine.evaluate(Subject.builder().id("s").build()));
    LlmClient alwaysAvailable =
        new LlmClient() {
          @Override
          public boolean isAvailable() {
            return true;
          }

          @Override
          public String model() {
            return "m";
          }

          @Override
          public String chat(String system, String user) {
            return "{}";
          }
        };
    assertThrows(
        DecisionException.class,
        () -> new LlmDecisionEngine(alwaysAvailable, "s").evaluate(null));
  }

  @Test
  void theModelEngineLetsAnLlmFailureBecomeADecisionFailure() {
    LlmClient failing =
        new LlmClient() {
          @Override
          public boolean isAvailable() {
            return true;
          }

          @Override
          public String model() {
            return "m";
          }

          @Override
          public String chat(String system, String user) throws LlmException {
            throw new LlmException("endpoint down", true);
          }
        };
    DecisionException failure =
        assertThrows(
            DecisionException.class,
            () -> new LlmDecisionEngine(failing, "s").evaluate(Subject.builder().id("s").build()));
    assertTrue(failure.getMessage().contains("endpoint down"), failure.getMessage());
  }

  @Test
  void theModelEngineParsesTheExploitableAliasAndABadReply() throws Exception {
    LlmDecisionEngine engine =
        new LlmDecisionEngine(new NoNetworkClient(), "s");
    Decision decision =
        engine.parse(
            Subject.builder().id("s").build(),
            "{\"verdict\":\"confirmed\",\"confidence\":2,\"exploitable\":true}");
    assertEquals(Verdict.CONFIRMED, decision.getVerdict());
    assertEquals(1.0, decision.getConfidence(), "confidence is clamped");
    assertTrue(decision.isActionable(), "exploitable is an alias for actionable");
    assertThrows(
        DecisionException.class,
        () -> engine.parse(Subject.builder().id("s").build(), "not json"));
    Decision unknownVerdict =
        engine.parse(Subject.builder().id("s").build(), "{\"verdict\":\"MAYBE\"}");
    assertEquals(Verdict.SUSPICIOUS, unknownVerdict.getVerdict());
  }

  @Test
  void theModelEngineTruncatesALongPayloadInThePrompt() {
    StringBuilder payload = new StringBuilder();
    for (int i = 0; i < LlmDecisionEngine.MAX_PAYLOAD_CHARS + 50; i++) {
      payload.append('x');
    }
    Subject subject =
        Subject.builder().id("s").description("d").payload(payload.toString()).signal("k", 1).build();
    String prompt = LlmDecisionEngine.buildPrompt(subject);
    assertTrue(prompt.contains("..."), prompt);
    assertTrue(prompt.contains("  k=1"), prompt);
    Subject bare = Subject.builder().id("s").build();
    assertNull(LlmDecisionEngine.buildPrompt(bare).contains("Category") ? "x" : null);
  }

  // ===== the wire, for the engine's real call =====

  @Test
  void theModelEngineCallsTheClientAndReturnsAParsedDecision() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          readAll(exchange.getRequestBody());
          byte[] body =
              ("{\"choices\":[{\"message\":{\"content\":" + Json.quote(
                      "{\"verdict\":\"CONFIRMED\",\"confidence\":0.8,\"rationale\":\"r\"}")
                  + "}}]}")
                  .getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
          }
        });
    server.start();
    String endpoint =
        "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions";
    LlmDecisionEngine engine =
        new LlmDecisionEngine(
            new OpenAiCompatibleLlmClient(new LlmConfig(endpoint, null, "m", 5000)),
            "you judge one subject",
            "judge");
    Decision decision = engine.evaluate(Subject.builder().id("s1").description("d").build());
    assertEquals(Verdict.CONFIRMED, decision.getVerdict());
    assertEquals(0.8, decision.getConfidence(), 1e-9);
    assertEquals("judge", decision.getEngine());
  }

  // ===== helpers =====

  private static List<String> engineNames(DecisionPipeline pipeline) {
    List<String> names = new java.util.ArrayList<>();
    for (DecisionEngine engine : pipeline.engines()) {
      names.add(engine.name());
    }
    return names;
  }

  private static byte[] readAll(InputStream in) throws java.io.IOException {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    byte[] buffer = new byte[4096];
    int read;
    while ((read = in.read(buffer)) != -1) {
      out.write(buffer, 0, read);
    }
    return out.toByteArray();
  }

  /** A client that is available but never called by the tests that use it. */
  private static final class NoNetworkClient implements LlmClient {
    @Override
    public boolean isAvailable() {
      return true;
    }

    @Override
    public String model() {
      return "m";
    }

    @Override
    public String chat(String system, String user) {
      return "{}";
    }
  }
}
