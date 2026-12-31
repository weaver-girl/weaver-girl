package com.github.cc11001100.weavergirl.api.ai.llm;

/**
 * One completed model call, for a usage ledger, a cost report or a per-feature budget.
 *
 * <p>The client reports each call to the installers' listener after it finishes — success or
 * failure — so a product can meter cost without parsing replies itself. A call that failed before
 * reaching the provider carries {@link LlmUsage#NONE} and its {@link #failure()}; a call whose
 * reply the provider returned carries the reply's usage. The record never carries a credential,
 * a prompt or a reply body: only the model name, the duration, the attempt count and the usage.
 *
 * <p>Immutable.
 *
 * @since 1.2.0
 */
public final class LlmCall {

  private final String model;
  private final long durationMs;
  private final int attempts;
  private final LlmUsage usage;
  private final LlmException failure;

  private LlmCall(
      String model, long durationMs, int attempts, LlmUsage usage, LlmException failure) {
    this.model = model == null ? "" : model;
    this.durationMs = Math.max(0, durationMs);
    this.attempts = Math.max(1, attempts);
    this.usage = usage == null ? LlmUsage.NONE : usage;
    this.failure = failure;
  }

  /**
   * A call that produced a reply.
   *
   * @param model the model name
   * @param durationMs how long the call took, including retries
   * @param attempts how many HTTP attempts the client made
   * @param usage the provider's usage, or null when it reported none
   * @return the record
   */
  public static LlmCall completed(
      String model, long durationMs, int attempts, LlmUsage usage) {
    return new LlmCall(model, durationMs, attempts, usage, null);
  }

  /**
   * A call that failed.
   *
   * @param model the model name
   * @param durationMs how long the attempts took
   * @param attempts how many HTTP attempts the client made
   * @param usage zero for a call that never reached the provider, or the last usage when it did
   * @param failure why the call failed
   * @return the record
   */
  public static LlmCall failed(
      String model, long durationMs, int attempts, LlmUsage usage, LlmException failure) {
    return new LlmCall(model, durationMs, attempts, usage, failure);
  }

  /** @return the model name, never null (possibly empty) */
  public String model() {
    return model;
  }

  /** @return how long the call took in milliseconds, retries included */
  public long durationMs() {
    return durationMs;
  }

  /** @return how many HTTP attempts the client made */
  public int attempts() {
    return attempts;
  }

  /** @return the provider's usage, or {@link LlmUsage#NONE} */
  public LlmUsage usage() {
    return usage;
  }

  /** @return the failure, or null when the call succeeded */
  public LlmException failure() {
    return failure;
  }

  /** @return true when the call produced a reply */
  public boolean isSuccess() {
    return failure == null;
  }

  @Override
  public String toString() {
    return "LlmCall{model="
        + model
        + ", durationMs="
        + durationMs
        + ", attempts="
        + attempts
        + ", usage="
        + usage
        + ", success="
        + isSuccess()
        + "}";
  }
}
