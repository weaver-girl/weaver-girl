package com.github.cc11001100.weavergirl.api.ai.llm;

/**
 * A language-model call could not complete, or could not be attempted.
 *
 * <p>The message never carries the API key or the endpoint's path; it names the endpoint's host
 * and the failure, so a failed call can go into a log or a management response as it is.
 *
 * <p>{@link #isRetryable()} separates "try again" (a timeout, a connection reset, a 429, a 5xx)
 * from "fix the configuration" (a 4xx, a missing endpoint or key), so a caller can fall back to a
 * deterministic path instead of repeating a call that cannot succeed.
 *
 * @since 1.2.0
 */
public class LlmException extends Exception {

  private static final long serialVersionUID = 1L;

  private final boolean retryable;

  /**
   * Creates a non-retryable failure.
   *
   * @param message what failed
   */
  public LlmException(String message) {
    this(message, false, null);
  }

  /**
   * Creates a non-retryable failure with a cause.
   *
   * @param message what failed
   * @param cause the underlying failure, or null
   */
  public LlmException(String message, Throwable cause) {
    this(message, false, cause);
  }

  /**
   * Creates a failure.
   *
   * @param message what failed
   * @param retryable whether trying again could plausibly succeed
   */
  public LlmException(String message, boolean retryable) {
    this(message, retryable, null);
  }

  /**
   * Creates a failure.
   *
   * @param message what failed
   * @param retryable whether trying again could plausibly succeed
   * @param cause the underlying failure, or null
   */
  public LlmException(String message, boolean retryable, Throwable cause) {
    super(message, cause);
    this.retryable = retryable;
  }

  /**
   * Whether trying again could plausibly succeed.
   *
   * <p>True for a timeout, an IO failure, a 429 and a 5xx, and for a reply the provider cut short.
   * False for a 4xx (a bad key or a bad request will not improve by repeating it) and for a call
   * that was never attempted because the endpoint or key is missing.
   *
   * @return true when the caller should retry
   */
  public boolean isRetryable() {
    return retryable;
  }
}
