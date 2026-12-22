package com.github.cc11001100.weavergirl.api.ai.llm;

/**
 * A provider-neutral chat client: one system prompt, one user prompt, one reply text.
 *
 * <p>This is the transport half of the AI base. It knows an OpenAI-compatible {@code
 * /chat/completions} endpoint and nothing about what the answer means: a feature supplies its own
 * system prompt and parses its own reply. Changing providers is a config change, not a code change,
 * which is what lets the same client serve hook generation, judgement, sampling policy or anything
 * else a plugin builds on it.
 *
 * <p><b>Credentials.</b> An implementation sends the key only in the {@code Authorization} header.
 * It never puts it in a log line, an exception message or a reply. A failed call names the
 * endpoint's host and the failure only.
 *
 * <p><b>Signals.</b> Every failure is an {@link LlmException}; a caller that must keep working when
 * the model is unreachable (a hook, a span processor, a sampling strategy) catches it and falls
 * back to a deterministic path. Implementations must never throw another checked exception, and
 * must not let a failure propagate into the application's request path.
 *
 * <p>Obtain a client from {@link AiServices#llm()}, which answers the one the agent configured for
 * this process, or {@code null} when the capability is off.
 *
 * @since 1.2.0
 */
public interface LlmClient {

  /**
   * Whether this client can make a call right now: an endpoint and, when the endpoint needs one, a
   * key are configured.
   *
   * @return true when {@link #chat} can be attempted
   */
  boolean isAvailable();

  /**
   * The model name this client calls, for audit lines and decision provenance.
   *
   * @return the model name, never null; an empty string when none is configured
   */
  String model();

  /**
   * Sends one chat completion and returns the assistant message's content.
   *
   * <p>Runs synchronously on the caller's thread and may take as long as the request timeout, so
   * a caller on the application's request path should run it off that thread (a background worker,
   * a bounded queue) unless the feature is explicitly allowed to block. The implementation retries
   * a retryable failure a bounded number of times before giving up.
   *
   * @param system the system prompt: the role and the output contract
   * @param user the user prompt: the specific request
   * @return the model's reply text, never null (may be empty when the provider returned nothing)
   * @throws LlmException when the endpoint or key is missing, the call fails or times out, or the
   *     reply carries no content
   */
  String chat(String system, String user) throws LlmException;
}
