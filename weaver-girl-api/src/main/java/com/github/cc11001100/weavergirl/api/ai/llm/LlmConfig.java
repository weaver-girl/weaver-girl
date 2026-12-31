package com.github.cc11001100.weavergirl.api.ai.llm;

/**
 * Configuration of one OpenAI-compatible chat endpoint.
 *
 * <p>Immutable. The endpoint is the complete {@code /chat/completions} URL, so Azure-style
 * gateways and local servers (Ollama's {@code /v1/chat/completions}, vLLM) are configured exactly
 * the same way as the public API.
 *
 * <p>{@code isConfigured()} asks only whether an endpoint is set (and, when {@code
 * requireApiKey} is true, a key too). A local model often needs no key, so an empty key is
 * allowed by default.
 *
 * @since 1.2.0
 */
public final class LlmConfig {

  /** The timeout when none is configured. */
  public static final int DEFAULT_TIMEOUT_MS = 20_000;

  /** The attempt count when none is configured (the first call plus two retries). */
  public static final int DEFAULT_MAX_ATTEMPTS = 3;

  /** The first backoff step when none is configured. */
  public static final long DEFAULT_RETRY_BASE_MS = 200L;

  private final String endpoint;
  private final String apiKey;
  private final String model;
  private final int timeoutMs;
  private final int maxAttempts;
  private final long retryBaseMs;
  private final boolean requireApiKey;

  /**
   * Creates a configuration with the default timeout, retry count and backoff, and without
   * requiring a key.
   *
   * @param endpoint the complete chat-completions URL, or null to leave the client unavailable
   * @param apiKey the bearer key, or null/empty for an endpoint that needs none
   * @param model the model name, or null to let the endpoint use its default
   * @param timeoutMs the request timeout in milliseconds, or 0 for the default
   */
  public LlmConfig(String endpoint, String apiKey, String model, int timeoutMs) {
    this(
        endpoint,
        apiKey,
        model,
        timeoutMs,
        DEFAULT_MAX_ATTEMPTS,
        DEFAULT_RETRY_BASE_MS,
        false);
  }

  /**
   * Creates a configuration.
   *
   * @param endpoint the complete chat-completions URL, or null to leave the client unavailable
   * @param apiKey the bearer key, or null/empty for an endpoint that needs none
   * @param model the model name, or null to let the endpoint use its default
   * @param timeoutMs the request timeout in milliseconds, or 0 for the default
   * @param maxAttempts total tries for a retryable failure (1 = no retry); 0 for the default
   * @param retryBaseMs the first backoff step in milliseconds; the step doubles per retry, capped
   *     at two seconds; a negative value means the default
   * @param requireApiKey whether {@link #isConfigured()} also requires a non-empty key
   */
  public LlmConfig(
      String endpoint,
      String apiKey,
      String model,
      int timeoutMs,
      int maxAttempts,
      long retryBaseMs,
      boolean requireApiKey) {
    this.endpoint = endpoint == null ? null : endpoint.trim();
    this.apiKey = apiKey == null || apiKey.isEmpty() ? null : apiKey;
    this.model = model == null || model.trim().isEmpty() ? "" : model.trim();
    this.timeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
    this.maxAttempts = maxAttempts > 0 ? maxAttempts : DEFAULT_MAX_ATTEMPTS;
    this.retryBaseMs = retryBaseMs >= 0 ? retryBaseMs : DEFAULT_RETRY_BASE_MS;
    this.requireApiKey = requireApiKey;
  }

  /**
   * Builds a configuration with the default retry policy.
   *
   * @param endpoint the complete chat-completions URL, or null
   * @param apiKey the bearer key, or null/empty for an endpoint that needs none
   * @param model the model name, or null
   * @param timeoutMs the request timeout in milliseconds, or 0 for the default
   * @return the configuration
   */
  public static LlmConfig from(String endpoint, String apiKey, String model, int timeoutMs) {
    return new LlmConfig(endpoint, apiKey, model, timeoutMs);
  }

  /**
   * Whether a call can be attempted: an endpoint is set, and a key is set when one is required.
   *
   * <p>"A key is set" means a non-empty key. An endpoint that requires a key and was configured
   * with an empty one is not usable, without a round trip to discover it.
   *
   * @return true when the client is usable
   */
  public boolean isConfigured() {
    if (endpoint == null || endpoint.isEmpty()) {
      return false;
    }
    return !requireApiKey || apiKey != null;
  }

  /**
   * Whether this configuration describes a usable endpoint: the URL parses and is {@code http} or
   * {@code https}.
   *
   * <p>{@link #isConfigured()} only checks that a key, a model and the endpoint's text are set; a
   * mistyped endpoint ("api.openai.com/v1/chat/completions" with no scheme, or a host the URL
   * parser rejects) is still "configured" and would only fail at the first call. This is what a
   * startup validation and a status endpoint should ask instead.
   *
   * @return true when the endpoint is a well formed {@code http}/{@code https} URL
   */
  public boolean hasUsableEndpoint() {
    if (!isConfigured() || endpoint == null) {
      return false;
    }
    try {
      java.net.URL url = new java.net.URL(endpoint);
      String protocol = url.getProtocol();
      if (protocol == null) {
        return false;
      }
      protocol = protocol.toLowerCase(java.util.Locale.ROOT);
      return ("http".equals(protocol) || "https".equals(protocol))
          && url.getHost() != null
          && !url.getHost().isEmpty();
    } catch (java.net.MalformedURLException malformed) {
      return false;
    }
  }

  /** @return the complete chat-completions URL, or null */
  public String endpoint() {
    return endpoint;
  }

  /** @return the bearer key, or null; never put it in a log line */
  String apiKey() {
    return apiKey;
  }

  /** @return the model name, or an empty string when none is configured */
  public String model() {
    return model;
  }

  /** @return the request timeout in milliseconds */
  public int timeoutMs() {
    return timeoutMs;
  }

  /** @return total tries for a retryable failure */
  public int maxAttempts() {
    return maxAttempts;
  }

  /** @return the first backoff step in milliseconds */
  public long retryBaseMs() {
    return retryBaseMs;
  }

  /** @return whether a non-empty key is required for the client to be usable */
  public boolean requiresApiKey() {
    return requireApiKey;
  }

  /**
   * A one-line description for logs and the status report. The key is never part of it.
   *
   * @return a description naming the endpoint's host and the model
   */
  @Override
  public String toString() {
    return "LlmConfig{endpointHost="
        + OpenAiCompatibleLlmClient.hostOf(endpoint)
        + ", model="
        + (model.isEmpty() ? "(endpoint default)" : model)
        + ", timeoutMs="
        + timeoutMs
        + "}";
  }
}
