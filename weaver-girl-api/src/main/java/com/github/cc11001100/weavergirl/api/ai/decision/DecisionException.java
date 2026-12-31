package com.github.cc11001100.weavergirl.api.ai.decision;

/**
 * The judgement could not be produced.
 *
 * <p>An engine throws this when it cannot decide — a model call failed, the reply did not parse,
 * the engine is not configured. {@link DecisionPipeline} treats it as "move on to the next
 * engine", which is how a pipeline always ends on the deterministic floor. A caller that calls an
 * engine directly must catch it and decide its own fallback.
 *
 * @since 1.2.0
 */
public class DecisionException extends Exception {

  private static final long serialVersionUID = 1L;

  /**
   * Creates the exception.
   *
   * @param message why the engine could not decide
   */
  public DecisionException(String message) {
    super(message);
  }

  /**
   * Creates the exception with a cause.
   *
   * @param message why the engine could not decide
   * @param cause the underlying failure, or null
   */
  public DecisionException(String message, Throwable cause) {
    super(message, cause);
  }
}
