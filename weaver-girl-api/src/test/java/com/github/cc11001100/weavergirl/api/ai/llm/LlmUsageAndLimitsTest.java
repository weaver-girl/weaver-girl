package com.github.cc11001100.weavergirl.api.ai.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.ai.json.Json;
import com.sun.net.httpserver.HttpServer;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The call accounting and the two protections that sit in front of a paid endpoint: the provider's
 * usage block, the per-call and process-wide rate caps, and the consecutive-failure breaker.
 */
class LlmUsageAndLimitsTest {

  private HttpServer server;

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
      server = null;
    }
    LlmRateLimits.clear();
  }

  // ===== usage =====

  @Test
  void theUsageBlockIsReadFromTheOpenAiShapeAndItsAliases() throws Exception {
    LlmUsage usage =
        OpenAiCompatibleLlmClient.extractUsage(
            "{\"choices\":[{\"message\":{\"content\":\"x\"}}],"
                + "\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3,\"total_tokens\":15}}");
    assertEquals(12, usage.promptTokens());
    assertEquals(3, usage.completionTokens());
    assertEquals(15, usage.totalTokens());
    assertTrue(usage.isReported());

    LlmUsage alias =
        OpenAiCompatibleLlmClient.extractUsage(
            "{\"usage\":{\"input_tokens\":7,\"output_tokens\":2}}");
    assertEquals(7, alias.promptTokens());
    assertEquals(2, alias.completionTokens());
    assertEquals(9, alias.totalTokens(), "the total is derived when the provider omits it");
    assertTrue(alias.isReported());
  }

  @Test
  void aMissingOrMalformedUsageBlockIsNeverTreatedAsAnOvercount() {
    assertEquals(LlmUsage.NONE, OpenAiCompatibleLlmClient.extractUsage("{\"choices\":[]}"));
    assertEquals(LlmUsage.NONE, OpenAiCompatibleLlmClient.extractUsage("not json"));
    assertEquals(LlmUsage.NONE, OpenAiCompatibleLlmClient.extractUsage("{\"usage\":7}"));
    assertEquals(LlmUsage.NONE, OpenAiCompatibleLlmClient.extractUsage(null));
    assertEquals(
        LlmUsage.NONE,
        OpenAiCompatibleLlmClient.extractUsage("{\"usage\":{\"prompt_tokens\":0}}"));
    assertFalse(LlmUsage.NONE.isReported());
  }

  @Test
  void theUsageRecordClampsToNonNegativeAndDerivesTheTotal() {
    LlmUsage usage = LlmUsage.of(-5, -3, 0);
    assertEquals(0, usage.promptTokens());
    assertEquals(0, usage.completionTokens());
    assertEquals(0, usage.totalTokens());
    assertFalse(usage.isReported());
    assertEquals(6, LlmUsage.of(4, 2, 0).totalTokens());
    assertEquals(99, LlmUsage.of(4, 2, 99).totalTokens(), "the provider's total wins when given");
  }

  @Test
  void aCallListenerReceivesTheEngineAndUsageOnSuccess() throws Exception {
    String endpoint = start(200, choice("hi", "\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2}"));
    final AtomicReference<LlmCall> received = new AtomicReference<>();
    OpenAiCompatibleLlmClient client =
        new OpenAiCompatibleLlmClient(new LlmConfig(endpoint, null, "m", 5000));
    client.addCallListener(
        new OpenAiCompatibleLlmClient.CallListener() {
          @Override
          public void onCall(LlmCall call) {
            received.set(call);
          }
        });
    assertEquals("hi", client.chat("s", "u"));
    LlmCall call = received.get();
    assertNotNull(call);
    assertTrue(call.isSuccess());
    assertEquals("m", call.model());
    assertEquals(1, call.attempts());
    assertEquals(5, call.usage().promptTokens());
    assertEquals(2, call.usage().completionTokens());
    assertNull(call.failure());
    assertFalse(
        client.removeCallListener(dummyListener()), "a listener that was never added is not removed");
  }

  @Test
  void aCallListenerNeverFailsTheCallEvenWhenItThrows() throws Exception {
    String endpoint = start(200, choice("ok", ""));
    OpenAiCompatibleLlmClient client =
        new OpenAiCompatibleLlmClient(new LlmConfig(endpoint, null, "m", 5000));
    client.addCallListener(
        new OpenAiCompatibleLlmClient.CallListener() {
          @Override
          public void onCall(LlmCall call) {
            throw new IllegalStateException("a ledger bug");
          }
        });
    assertEquals("ok", client.chat("s", "u"));
  }

  @Test
  void aFailedCallIsReportedToTheListenerWithTheFailure() throws Exception {
    String endpoint = start(401, "{\"error\":\"bad key\"}");
    final AtomicReference<LlmCall> received = new AtomicReference<>();
    OpenAiCompatibleLlmClient client =
        new OpenAiCompatibleLlmClient(new LlmConfig(endpoint, "sk", "m", 2000, 1, 0, false));
    client.addCallListener(
        new OpenAiCompatibleLlmClient.CallListener() {
          @Override
          public void onCall(LlmCall call) {
            received.set(call);
          }
        });
    assertThrows(LlmException.class, () -> client.chat("s", "u"));
    assertNotNull(received.get());
    assertFalse(received.get().isSuccess());
    assertNotNull(received.get().failure());
  }

  // ===== the limiter =====

  @Test
  void aRateCapRefusesTheExcessCallsAndRefusesLocally() throws Exception {
    String endpoint = start(200, choice("ok", ""));
    LlmRateLimiter cap = new LlmRateLimiter(1, 60_000, 0, 0);
    OpenAiCompatibleLlmClient client =
        new OpenAiCompatibleLlmClient(new LlmConfig(endpoint, null, "m", 2000), cap);
    assertEquals("ok", client.chat("s", "u"));
    LlmException refused = assertThrows(LlmException.class, () -> client.chat("s", "u"));
    assertFalse(refused.isRetryable(), "a local cap refusal is not a retryable provider failure");
    assertTrue(refused.getMessage().contains("rate cap"), refused.getMessage());
  }

  @Test
  void aSharedCapAppliesToAClientThatHasNoLocalCap() throws Exception {
    String endpoint = start(200, choice("ok", ""));
    LlmRateLimits.install(new LlmRateLimiter(1, 60_000, 0, 0));
    OpenAiCompatibleLlmClient client =
        new OpenAiCompatibleLlmClient(new LlmConfig(endpoint, null, "m", 2000));
    assertEquals("ok", client.chat("s", "u"));
    LlmException refused = assertThrows(LlmException.class, () -> client.chat("s", "u"));
    assertTrue(refused.getMessage().contains("shared"), refused.getMessage());
    assertFalse(refused.isRetryable());
  }

  @Test
  void aBreakerOpensAfterConsecutiveFailuresAndOneSuccessClosesIt() throws Exception {
    LlmRateLimiter breaker = new LlmRateLimiter(0, 1000, 2, 60_000);
    breaker.record(false);
    assertTrue(breaker.tryAcquire(), "one failure is not enough to open the breaker");
    breaker.record(false);
    assertFalse(breaker.tryAcquire(), "two failures open the breaker");
    breaker.record(true);
    assertTrue(breaker.tryAcquire(), "a success closes the breaker");
  }

  @Test
  void aBreakerThatOpensRefusesWithoutBillingTheProvider() throws Exception {
    String endpoint = start(503, "");
    LlmRateLimiter breaker = new LlmRateLimiter(0, 1000, 1, 60_000);
    OpenAiCompatibleLlmClient client =
        new OpenAiCompatibleLlmClient(
            new LlmConfig(endpoint, null, "m", 500, 1, 0, false), breaker);
    assertThrows(LlmException.class, () -> client.chat("s", "u"));
    // The breaker is now open: the next call is refused locally, so the server is not asked.
    LlmException refused = assertThrows(LlmException.class, () -> client.chat("s", "u"));
    assertTrue(refused.getMessage().contains("breaker"), refused.getMessage());
    assertFalse(refused.isRetryable());
  }

  @Test
  void aRefundReturnsAPermitThatWasNotSpent() {
    LlmRateLimiter cap = new LlmRateLimiter(1, 60_000, 0, 0);
    assertTrue(cap.tryAcquire());
    cap.refund();
    assertTrue(cap.tryAcquire(), "the refunded permit is available again");
    assertFalse(cap.tryAcquire());
  }

  @Test
  void aLimiterWithNoCapAdmitsEveryCallAndItsWindowRestarts() throws Exception {
    LlmRateLimiter uncapped = new LlmRateLimiter(0, 1, 0, 0);
    for (int i = 0; i < 50; i++) {
      assertTrue(uncapped.tryAcquire());
    }
    LlmRateLimiter windowed = new LlmRateLimiter(1, 20, 0, 0);
    assertTrue(windowed.tryAcquire());
    assertFalse(windowed.tryAcquire());
    Thread.sleep(30);
    assertTrue(windowed.tryAcquire(), "the window rolls over");
  }

  @Test
  void aDefaultLimiterDescriptionIsSafeToLog() {
    String described = new LlmRateLimiter(5, 1000, 3, 60_000).describe();
    assertTrue(described.contains("permits=5/1000ms"), described);
    assertFalse(described.contains("sk-"), "a description never carries a credential");
    assertTrue(new LlmRateLimiter(0, 0, 0, 0).describe().contains("unlimited"));
  }

  @Test
  void aTokenBudgetRefusesAPromptThatWouldOverrunIt() throws Exception {
    String endpoint = start(200, choice("ok", ""));
    // A budget of 25 tokens: the 2 x 4-char prompt estimate is 2 tokens, well within.
    LlmRateLimiter budget = new LlmRateLimiter(0, 60_000, 0, 0, 25);
    OpenAiCompatibleLlmClient client =
        new OpenAiCompatibleLlmClient(new LlmConfig(endpoint, null, "m", 2000), budget);
    assertEquals("ok", client.chat("s", "u"));
    // A 200-character prompt estimates to ~51 tokens, over the remaining budget.
    String longPrompt = new String(new char[200]).replace('\0', 'x');
    LlmException refused = assertThrows(LlmException.class, () -> client.chat(longPrompt, "u"));
    assertTrue(refused.getMessage().contains("token budget"), refused.getMessage());
    assertFalse(refused.isRetryable());
  }

  @Test
  void aTokenBudgetIsSettledByTheProvidersReport() {
    LlmRateLimiter budget = new LlmRateLimiter(0, 60_000, 0, 0, 100);
    assertTrue(budget.tryReserveTokens(80));
    // The provider reports far less than estimated: the difference is returned.
    budget.settleTokens(80, LlmUsage.of(10, 5, 15));
    assertTrue(budget.tryReserveTokens(60), "the unused headroom is available again");
    assertFalse(budget.tryReserveTokens(30), "the remaining room is 20, not 30");
  }

  @Test
  void aTokenReservationWithNoAmountOnlyChecksHeadroom() {
    LlmRateLimiter budget = new LlmRateLimiter(0, 60_000, 0, 0, 10);
    assertTrue(budget.tryReserveTokens(0), "an empty window has room");
    budget.recordUsage(LlmUsage.of(9, 0, 9));
    assertTrue(budget.tryReserveTokens(0), "9 of 10 spent still has room");
    budget.recordUsage(LlmUsage.of(2, 0, 2));
    assertFalse(budget.tryReserveTokens(0), "11 of 10 spent has no room");
  }

  @Test
  void installingAProcessCapReplacesThePreviousOneAndClearLiftsIt() {
    LlmRateLimits.install(new LlmRateLimiter(1, 60_000, 0, 0));
    assertNotNull(LlmRateLimits.get());
    LlmRateLimits.install(new LlmRateLimiter(2, 60_000, 0, 0));
    assertNotNull(LlmRateLimits.get());
    LlmRateLimits.clear();
    assertNull(LlmRateLimits.get());
  }

  // ===== helpers =====

  private static OpenAiCompatibleLlmClient.CallListener dummyListener() {
    return new OpenAiCompatibleLlmClient.CallListener() {
      @Override
      public void onCall(LlmCall call) {
        // never registered, so removal is a no-op
      }
    };
  }

  private String start(int status, final String body) throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          readAll(exchange.getRequestBody());
          byte[] payload = body.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(status, payload.length == 0 ? -1 : payload.length);
          if (payload.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
              out.write(payload);
            }
          }
          exchange.close();
        });
    server.start();
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions";
  }

  private static String choice(String content, String extra) {
    String usage = extra == null || extra.isEmpty() ? "" : "," + extra;
    return "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":"
        + Json.quote(content)
        + "}}]"
        + usage
        + "}";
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
}
