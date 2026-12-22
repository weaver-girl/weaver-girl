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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The shipped OpenAI-compatible client: request/response shapes, retry policy, credential hygiene
 * and the malformed-endpoint and malformed-reply cases. Every test binds a local server on
 * {@code 127.0.0.1} with port 0, so the suite makes no external request.
 */
class OpenAiCompatibleLlmClientTest {

  private HttpServer server;

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
      server = null;
    }
  }

  // ===== construction and configuration =====

  @Test
  void aNullConfigIsRefused() {
    assertThrows(IllegalArgumentException.class, () -> new OpenAiCompatibleLlmClient(null));
  }

  @Test
  void aClientWithoutAnEndpointIsUnavailableAndRefusesACall() {
    LlmClient client = new OpenAiCompatibleLlmClient(new LlmConfig(null, "k", "m", 0));
    assertFalse(client.isAvailable());
    LlmException failure = assertThrows(LlmException.class, () -> client.chat("s", "u"));
    assertFalse(failure.isRetryable(), "an unconfigured client is a configuration error");
    assertEquals("m", client.model(), "the model name is what was configured, even with no endpoint");
  }

  @Test
  void aKeyRequiringEndpointWithoutAKeyIsUnavailable() {
    LlmClient client =
        new OpenAiCompatibleLlmClient(
            new LlmConfig("http://127.0.0.1:1/v1", null, "m", 0, 3, 200, true));
    assertFalse(client.isAvailable());
  }

  @Test
  void aNullPromptIsRefusedBeforeTheCall() {
    LlmClient client =
        new OpenAiCompatibleLlmClient(new LlmConfig("http://127.0.0.1:1/v1", null, "m", 0));
    assertThrows(LlmException.class, () -> client.chat(null, "u"));
    assertThrows(LlmException.class, () -> client.chat("s", null));
  }

  // ===== the request =====

  @Test
  void theRequestBodyIsValidJsonWithOneSystemAndOneUserMessage() throws Exception {
    AtomicReference<String> body = new AtomicReference<>();
    String endpoint = start(200, "ok", body, null);
    LlmClient client =
        new OpenAiCompatibleLlmClient(new LlmConfig(endpoint, "sk-secret", "m", 5000));
    assertEquals("ok", client.chat("you judge", "the subject"));
    String sent = body.get();
    assertTrue(sent.contains("\"role\":\"system\""), sent);
    assertTrue(sent.contains("\"role\":\"user\""), sent);
    assertTrue(sent.contains("\"temperature\":0"), sent);
    assertFalse(sent.contains("sk-secret"), "the key is never in the body");
    assertNotNull(Json.parseObject(sent));
  }

  @Test
  void aPromptWithQuotesAndNewlinesIsEscapedIntoTheBody() throws Exception {
    AtomicReference<String> body = new AtomicReference<>();
    String endpoint = start(200, "\"{\\\"a\\\":1}\"", body, null);
    LlmClient client =
        new OpenAiCompatibleLlmClient(new LlmConfig(endpoint, null, "m", 5000));
    client.chat("say \"hi\"\nnow", "line\nnext");
    // The body must still be one object the endpoint can parse.
    assertNotNull(Json.parseObject(body.get()));
  }

  // ===== retry policy =====

  @Test
  void aFourHundredIsNotRetried() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    HttpServer flaky = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    flaky.createContext(
        "/v1/chat/completions",
        exchange -> {
          calls.incrementAndGet();
          exchange.sendResponseHeaders(401, -1);
          exchange.close();
        });
    flaky.start();
    try {
      LlmClient client =
          new OpenAiCompatibleLlmClient(
              new LlmConfig("http://127.0.0.1:" + flaky.getAddress().getPort() + "/v1/chat/completions",
                  "sk-wrong", "m", 2000, 3, 10, false));
      LlmException failure = assertThrows(LlmException.class, () -> client.chat("s", "u"));
      assertFalse(failure.isRetryable(), "a 4xx is a configuration error, not a retry");
      assertEquals(1, calls.get(), "a 401 is attempted once");
      assertFalse(failure.getMessage().contains("sk-wrong"), failure.getMessage());
    } finally {
      flaky.stop(0);
    }
  }

  @Test
  void aRetryableFailureIsRetriedThenSucceeds() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    HttpServer flaky = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    flaky.createContext(
        "/v1/chat/completions",
        exchange -> {
          int attempt = calls.incrementAndGet();
          if (attempt < 2) {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
            return;
          }
          byte[] payload = clearChoice("second time").getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, payload.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(payload);
          }
        });
    flaky.start();
    try {
      LlmClient client =
          new OpenAiCompatibleLlmClient(
              new LlmConfig("http://127.0.0.1:" + flaky.getAddress().getPort() + "/v1/chat/completions",
                  null, "m", 2000, 3, 10, false));
      assertEquals("second time", client.chat("s", "u"));
      assertEquals(2, calls.get());
    } finally {
      flaky.stop(0);
    }
  }

  @Test
  void aZeroBackoffRetriesWithoutSleeping() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    HttpServer flaky = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    flaky.createContext(
        "/v1/chat/completions",
        exchange -> {
          calls.incrementAndGet();
          exchange.sendResponseHeaders(429, -1);
          exchange.close();
        });
    flaky.start();
    try {
      LlmClient client =
          new OpenAiCompatibleLlmClient(
              new LlmConfig(
                  "http://127.0.0.1:" + flaky.getAddress().getPort() + "/v1/chat/completions",
                  null, "m", 2000, 2, 0, false));
      LlmException failure = assertThrows(LlmException.class, () -> client.chat("s", "u"));
      assertTrue(failure.isRetryable());
      assertEquals(2, calls.get(), "the retry count is honored; a zero backoff just skips the sleep");
    } finally {
      flaky.stop(0);
    }
  }

  // ===== reply extraction =====

  @Test
  void aReplyWithNoChoicesFallsBackToThePositionalScan() throws Exception {
    assertEquals(
        "hello",
        OpenAiCompatibleLlmClient.extractContent("garbage \"content\" : \"hello\" trailing"));
  }

  @Test
  void aReplyWithAColonButNoQuoteHasNoContent() {
    LlmException failure =
        assertThrows(
            LlmException.class,
            () -> OpenAiCompatibleLlmClient.extractContent("{\"content\": null}"));
    assertTrue(failure.isRetryable());
  }

  @Test
  void aChoicesFieldThatIsNotAListFallsBackToTheScan() throws Exception {
    // choices is an object, not a list: the envelope path declines, and there is no "content".
    assertThrows(
        LlmException.class,
        () -> OpenAiCompatibleLlmClient.extractContent("{\"choices\":{\"x\":1}}"));
    // A first element that is not an object likewise declines.
    assertThrows(
        LlmException.class,
        () -> OpenAiCompatibleLlmClient.extractContent("{\"choices\":[\"x\"]}"));
    // A message that is not an object is refused; a numeric content is rendered as text (models
    // sometimes answer a number where a string is expected).
    assertThrows(
        LlmException.class,
        () -> OpenAiCompatibleLlmClient.extractContent("{\"choices\":[{\"message\":1}]}"));
    assertEquals(
        "7",
        OpenAiCompatibleLlmClient.extractContent("{\"choices\":[{\"message\":{\"content\":7}}]}"));
    // A content the provider emitted as null is no text either.
    assertThrows(
        LlmException.class,
        () -> OpenAiCompatibleLlmClient.extractContent(
            "{\"choices\":[{\"message\":{\"content\":null}}]}"));
  }

  @Test
  void theStringReaderKeepsAMalformedBackslashUAsText() throws Exception {
    // A backslash-u with an invalid hex sequence is emitted as the two characters plus the
    // digits, not dropped.
    assertEquals(
        "\\" + "uZZZZ",
        OpenAiCompatibleLlmClient.extractContent("{\"content\":\"\\" + "uZZZZ\"}"));
    // The same when the digits are truncated by the quote.
    assertEquals(
        "\\" + "u12",
        OpenAiCompatibleLlmClient.extractContent("{\"content\":\"\\" + "u12\"}"));
  }

  // ===== the config description =====

  @Test
  void theConfigDescriptionNamesTheHostAndNeverTheKey() {
    LlmConfig configured =
        new LlmConfig("http://example.com/v1/chat/completions", "sk-secret", "m", 100);
    assertTrue(configured.toString().contains("example.com"), configured.toString());
    assertFalse(configured.toString().contains("sk-secret"), configured.toString());
    // A URL the parser rejects is described as configured, never echoed.
    LlmConfig malformed = new LlmConfig("://bad", "sk-secret", "m", 100);
    assertTrue(malformed.toString().contains("(configured)"), malformed.toString());
  }

  // ===== helpers =====

  /**
   * Starts a server that answers {@code status} with {@code body} (or a plain status when the body
   * is null), recording the request body and answering a bare 200 when {@code status} is 200 and the
   * body is a JSON string.
   *
   * @param status the status to answer
   * @param body the body, or a JSON string literal wrapped into a chat completion choice
   * @param recorded receives the request body
   * @param unused reserved for symmetry with the test in AiServicesTest
   * @return the endpoint URL
   * @throws Exception when the server cannot bind
   */
  private String start(
      int status, final String body, AtomicReference<String> recorded, Object unused)
      throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          byte[] received = readAll(exchange.getRequestBody());
          recorded.set(new String(received, StandardCharsets.UTF_8));
          byte[] payload = clearChoice(body).getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(status, payload.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(payload);
          }
        });
    server.start();
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions";
  }

  private static String clearChoice(String content) {
    return "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":"
        + Json.quote(content)
        + "}}]}";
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
