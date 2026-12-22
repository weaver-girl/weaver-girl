package com.github.cc11001100.weavergirl.api.ai.llm;

import com.github.cc11001100.weavergirl.api.ai.json.Json;
import com.github.cc11001100.weavergirl.api.ai.json.JsonException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The {@link LlmClient} the agent ships: an OpenAI-compatible {@code POST /chat/completions} over
 * {@link HttpURLConnection}.
 *
 * <p>It is deliberately dependency-free. The agent must not pull an HTTP or JSON library into its
 * class loader for a capability many deployments keep off, and it must keep running on Java 8, so
 * the request is built with {@link Json#quote} and the reply is read with {@link Json}.
 *
 * <p><b>Credentials.</b> The key is written only into the {@code Authorization: Bearer} header. It
 * is never part of a log line, an exception message or a reply. A failure reports the endpoint's
 * host and the HTTP status (or the exception's type), never the request headers or the body.
 *
 * <p><b>Retries.</b> A retryable failure ({@link LlmException#isRetryable()}) is attempted up to
 * {@link LlmConfig#maxAttempts()} times with exponential backoff ({@link
 * LlmConfig#retryBaseMs()} doubled per try, capped at two seconds). A 4xx and a missing
 * configuration are not retried.
 *
 * @since 1.2.0
 */
public final class OpenAiCompatibleLlmClient implements LlmClient {

  /**
   * Receives the outcome of each call this client places, for a usage ledger or a cost budget.
   *
   * <p>Called synchronously on the thread that placed the call, after it ends; keep it quick and
   * never let it throw (the client isolates it, so a broken listener does not fail the call).
   */
  public interface CallListener {

    /**
     * One call ended.
     *
     * @param call the outcome, success or failure, with the provider's usage when it reported one
     */
    void onCall(LlmCall call);
  }

  private final LlmConfig config;
  private final LlmRateLimiter limiter;
  private final CopyOnWriteArrayList<CallListener> listeners = new CopyOnWriteArrayList<>();

  /**
   * Creates a client over a fixed configuration with no local cap.
   *
   * @param config the endpoint, key, model and timeouts; must not be null
   */
  public OpenAiCompatibleLlmClient(LlmConfig config) {
    this(config, null);
  }

  /**
   * Creates a client over a fixed configuration with a rate cap and breaker.
   *
   * @param config the endpoint, key, model and timeouts; must not be null
   * @param limiter the cap, or null for none; {@link #chat} refines the shared
   *     {@link LlmRateLimits} cap on top of it
   */
  public OpenAiCompatibleLlmClient(LlmConfig config, LlmRateLimiter limiter) {
    if (config == null) {
      throw new IllegalArgumentException("config");
    }
    this.config = config;
    this.limiter = limiter;
  }

  /**
   * Registers a listener for each completed call.
   *
   * @param listener the listener; registering the same instance twice is a no-op
   */
  public void addCallListener(CallListener listener) {
    if (listener != null && !listeners.contains(listener)) {
      listeners.add(listener);
    }
  }

  /**
   * Removes a listener.
   *
   * @param listener the listener to remove
   * @return true when it was registered
   */
  public boolean removeCallListener(CallListener listener) {
    return listener != null && listeners.remove(listener);
  }

  @Override
  public boolean isAvailable() {
    return config.isConfigured();
  }

  @Override
  public String model() {
    return config.model();
  }

  @Override
  public String chat(String system, String user) throws LlmException {
    if (!isAvailable()) {
      throw new LlmException("LLM endpoint or key not configured");
    }
    if (system == null || user == null) {
      throw new LlmException("system and user prompts are required");
    }
    // A model's prompt is roughly four characters per token; reserving an estimate up front lets a
    // token budget refuse an oversized prompt before it is billed, not after.
    long estimatedTokens = (long) Math.ceil((system.length() + user.length()) / 4.0);
    // The local limiter and the process-wide one both have to admit the call. The shared one is
    // asked last so a locally-throttled call does not spend the shared budget.
    if (limiter != null && !limiter.tryAcquire()) {
      throw refuse("the local model rate cap is exhausted or the breaker is open");
    }
    if (limiter != null && !limiter.tryReserveTokens(estimatedTokens)) {
      limiter.refund();
      throw refuse("the local model token budget is exhausted for this window");
    }
    LlmRateLimiter shared = LlmRateLimits.get();
    if (shared != null && !shared.tryAcquire()) {
      if (limiter != null) {
        limiter.refund();
        limiter.settleTokens(estimatedTokens, null);
      }
      throw refuse("the shared model rate cap is exhausted or the breaker is open");
    }
    if (shared != null && shared != limiter && !shared.tryReserveTokens(estimatedTokens)) {
      if (limiter != null) {
        limiter.refund();
        limiter.settleTokens(estimatedTokens, null);
      }
      shared.refund();
      throw refuse("the shared model token budget is exhausted for this window");
    }
    long startedAt = System.currentTimeMillis();
    int attempts = 0;
    LlmException lastFailure = null;
    String body = requestBody(system, user);
    for (int attempt = 1; attempt <= config.maxAttempts(); attempt++) {
      attempts = attempt;
      LlmUsage usage = LlmUsage.NONE;
      try {
        String reply = post(body);
        usage = extractUsage(reply);
        String content = extractContent(reply);
        record(true, startedAt, attempts, usage, null, estimatedTokens);
        return content;
      } catch (LlmException failure) {
        lastFailure = failure;
        if (!failure.isRetryable() || attempt == config.maxAttempts()) {
          record(false, startedAt, attempts, usage, failure, estimatedTokens);
          throw failure;
        }
        sleepBackoff(attempt);
      }
    }
    throw lastFailure != null ? lastFailure : new LlmException("LLM call failed");
  }

  /** A non-retryable refusal from a limiter: repeating it cannot succeed. */
  private LlmException refuse(String message) {
    return new LlmException(message, false);
  }

  /** Records the outcome to the limiters and the listeners. */
  private void record(
      boolean success,
      long startedAt,
      int attempts,
      LlmUsage usage,
      LlmException failure,
      long reservedTokens) {
    long elapsed = System.currentTimeMillis() - startedAt;
    if (limiter != null) {
      limiter.record(success);
    }
    LlmRateLimiter shared = LlmRateLimits.get();
    if (shared != null && shared != limiter) {
      shared.record(success);
    }
    // The reservation is settled with the provider's report (or the estimate when it gave none),
    // so a caller that reserved high gets the difference back and a low estimate is corrected up.
    if (limiter != null) {
      limiter.settleTokens(reservedTokens, usage);
    }
    if (shared != null && shared != limiter) {
      shared.settleTokens(reservedTokens, usage);
    }
    if (listeners.isEmpty()) {
      return;
    }
    LlmCall call =
        success
            ? LlmCall.completed(config.model(), elapsed, attempts, usage)
            : LlmCall.failed(config.model(), elapsed, attempts, usage, failure);
    for (CallListener listener : listeners) {
      try {
        listener.onCall(call);
      } catch (RuntimeException ignored) {
        // A usage ledger must not fail the model call.
      }
    }
  }

  /** A chat-completions request body: one system message and one user message, temperature 0. */
  private String requestBody(String system, String user) {
    return "{"
        + "\"model\":"
        + Json.quote(config.model())
        + ","
        + "\"temperature\":0,"
        + "\"messages\":["
        + "{\"role\":\"system\",\"content\":"
        + Json.quote(system)
        + "},"
        + "{\"role\":\"user\",\"content\":"
        + Json.quote(user)
        + "}]}";
  }

  /** Exponential backoff between retries, capped so a bad provider cannot stall the caller. */
  private void sleepBackoff(int attempt) throws LlmException {
    long delay = config.retryBaseMs() << Math.min(attempt - 1, 4);
    if (delay > 2000L) {
      delay = 2000L;
    }
    if (delay <= 0) {
      return;
    }
    try {
      Thread.sleep(delay);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new LlmException("interrupted while retrying the model call", false, interrupted);
    }
  }

  private String post(String body) throws LlmException {
    HttpURLConnection connection = null;
    try {
      connection = (HttpURLConnection) new URL(config.endpoint()).openConnection();
      connection.setRequestMethod("POST");
      connection.setConnectTimeout(config.timeoutMs());
      connection.setReadTimeout(config.timeoutMs());
      connection.setDoOutput(true);
      connection.setRequestProperty("Content-Type", "application/json");
      if (config.apiKey() != null) {
        connection.setRequestProperty("Authorization", "Bearer " + config.apiKey());
      }
      try (OutputStream out = connection.getOutputStream()) {
        out.write(body.getBytes(StandardCharsets.UTF_8));
      }
      int status = connection.getResponseCode();
      if (status < 200 || status >= 300) {
        // The error body may echo request metadata; the caller only needs the status. The message
        // deliberately excludes every header and the key.
        throw new LlmException(
            "LLM endpoint " + hostOf(config.endpoint()) + " answered HTTP " + status,
            status == 429 || status >= 500);
      }
      return readAll(connection.getInputStream());
    } catch (LlmException failure) {
      throw failure;
    } catch (IOException failure) {
      // A timeout, a connection reset or a DNS hiccup is worth another try.
      throw new LlmException("LLM call failed: " + failure.getMessage(), true, failure);
    } finally {
      if (connection != null) {
        connection.disconnect();
      }
    }
  }

  /**
   * Pulls {@code choices[0].message.content} out of the reply.
   *
   * <p>The reply is parsed as JSON when it is a complete object, which reads escapes correctly.
   * A gateway that answers a fragment falls back to a positional scan of the first {@code
   * "content"} field. Either way a reply with no text is a retryable {@link LlmException}: the
   * provider cut the answer short rather than gave a usable one.
   *
   * @param reply the response body
   * @return the assistant message's content
   * @throws LlmException when the reply carries no content
   */
  public static String extractContent(String reply) throws LlmException {
    if (reply == null || reply.isEmpty()) {
      throw new LlmException("LLM reply was empty", true);
    }
    try {
      Map<String, Object> envelope = Json.parseObject(reply);
      Object choices = Json.get(envelope, "choices");
      if (choices instanceof List && !((List<?>) choices).isEmpty()) {
        Object first = ((List<?>) choices).get(0);
        if (first instanceof Map) {
          Object message = Json.get(Json.asObject(first), "message");
          if (message instanceof Map) {
            String content = Json.string(Json.asObject(message), "content");
            if (content != null) {
              return content;
            }
          }
        }
      }
    } catch (JsonException notAnEnvelope) {
      // A partial or wrapped body; the positional scan below still has a chance.
    }
    int content = reply.indexOf("\"content\"");
    if (content < 0) {
      throw new LlmException("LLM reply carried no content", true);
    }
    int colon = reply.indexOf(':', content + "\"content\"".length());
    if (colon < 0) {
      throw new LlmException("LLM reply carried no content", true);
    }
    int quote = reply.indexOf('"', colon);
    if (quote < 0) {
      // content: null, or a non-string content. Either way there is no text.
      throw new LlmException("LLM reply carried no content", true);
    }
    return readJsonString(reply, quote);
  }

  /**
   * Pulls the provider's {@code usage} block out of a reply.
   *
   * <p>The OpenAI-compatible shape is {@code usage.prompt_tokens / completion_tokens /
   * total_tokens}; some gateways use {@code input_tokens / output_tokens}. A reply without a
   * usable block yields {@link LlmUsage#NONE}, never a failure: usage is an accounting nicety, not
   * a reason to call a successful reply a failure.
   *
   * @param reply the response body, possibly null or not an envelope
   * @return the reported usage, or {@link LlmUsage#NONE}
   */
  public static LlmUsage extractUsage(String reply) {
    if (reply == null || reply.isEmpty()) {
      return LlmUsage.NONE;
    }
    Map<String, Object> envelope;
    try {
      envelope = Json.parseObject(reply);
    } catch (JsonException notAnEnvelope) {
      return LlmUsage.NONE;
    }
    Object block = Json.get(envelope, "usage");
    if (!(block instanceof Map)) {
      return LlmUsage.NONE;
    }
    Map<String, Object> usage;
    try {
      usage = Json.asObject(block);
    } catch (JsonException notAnObject) {
      return LlmUsage.NONE;
    }
    long prompt =
        (long) Json.number(usage, "prompt_tokens", Json.number(usage, "input_tokens", 0.0));
    long completion =
        (long) Json.number(usage, "completion_tokens", Json.number(usage, "output_tokens", 0.0));
    long total = (long) Json.number(usage, "total_tokens", 0.0);
    if (prompt == 0 && completion == 0 && total == 0) {
      return LlmUsage.NONE;
    }
    return LlmUsage.of(prompt, completion, total);
  }

  /**
   * Reads a JSON string value starting at {@code startQuote} (which must be {@code "}).
   *
   * @param source the text
   * @param startQuote the index of the opening double quote
   * @return the unescaped value
   * @throws LlmException when the string is unterminated
   */
  static String readJsonString(String source, int startQuote) throws LlmException {
    StringBuilder out = new StringBuilder();
    int i = startQuote + 1;
    while (i < source.length()) {
      char c = source.charAt(i);
      if (c == '"') {
        return out.toString();
      }
      if (c == '\\' && i + 1 < source.length()) {
        char next = source.charAt(i + 1);
        switch (next) {
          case 'n':
            out.append('\n');
            break;
          case 't':
            out.append('\t');
            break;
          case 'r':
            out.append('\r');
            break;
          case '"':
            out.append('"');
            break;
          case '\\':
            out.append('\\');
            break;
          case '/':
            out.append('/');
            break;
          case 'u':
            if (i + 5 < source.length()) {
              try {
                out.append((char) Integer.parseInt(source.substring(i + 2, i + 6), 16));
                i += 6;
                continue;
              } catch (NumberFormatException notHex) {
                out.append("\\u");
              }
            } else {
              out.append("\\u");
            }
            i += 2;
            continue;
          default:
            out.append(next);
        }
        i += 2;
        continue;
      }
      out.append(c);
      i++;
    }
    throw new LlmException("LLM reply was not JSON: unterminated string", true);
  }

  private static String readAll(InputStream in) throws IOException {
    try (InputStream stream = in) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int read;
      while ((read = stream.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return out.toString("UTF-8");
    }
  }

  /**
   * The endpoint's host, for an error message that never includes the key or the path.
   *
   * @param endpoint the configured URL, possibly null
   * @return the host, or a description when the URL is malformed or absent
   */
  static String hostOf(String endpoint) {
    if (endpoint == null || endpoint.isEmpty()) {
      return "(not configured)";
    }
    try {
      String host = new URL(endpoint).getHost();
      return host == null || host.isEmpty() ? "(configured)" : host;
    } catch (IOException malformed) {
      return "(configured)";
    }
  }
}
