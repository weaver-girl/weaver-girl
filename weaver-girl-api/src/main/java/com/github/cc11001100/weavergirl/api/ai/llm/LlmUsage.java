package com.github.cc11001100.weavergirl.api.ai.llm;

/**
 * Token usage a provider reported for one call.
 *
 * <p>Providers differ on which numbers they return; every field is a count, and a count the
 * provider did not report is {@code 0}. {@link #isReported()} tells "the provider said zero" from
 * "the provider sent no usage block" only through {@link #NONE}, so a budget that must not
 * overcount treats an unreported usage as unknown.
 *
 * <p>Immutable.
 *
 * @since 1.2.0
 */
public final class LlmUsage {

  /** The usage of a reply whose provider reported none. */
  public static final LlmUsage NONE = new LlmUsage(0, 0, 0);

  private final long promptTokens;
  private final long completionTokens;
  private final long totalTokens;

  private LlmUsage(long promptTokens, long completionTokens, long totalTokens) {
    this.promptTokens = Math.max(0, promptTokens);
    this.completionTokens = Math.max(0, completionTokens);
    // A provider that omits the total still lets a caller add the two halves.
    this.totalTokens =
        totalTokens > 0
            ? totalTokens
            : Math.max(0, this.promptTokens + this.completionTokens);
  }

  /**
   * Creates a usage record.
   *
   * @param promptTokens tokens in the request
   * @param completionTokens tokens in the reply
   * @param totalTokens the provider's total, or 0 to sum the halves
   * @return the usage
   */
  public static LlmUsage of(long promptTokens, long completionTokens, long totalTokens) {
    return new LlmUsage(promptTokens, completionTokens, totalTokens);
  }

  /** @return tokens in the request */
  public long promptTokens() {
    return promptTokens;
  }

  /** @return tokens in the reply */
  public long completionTokens() {
    return completionTokens;
  }

  /** @return the total, derived from the halves when the provider omitted it */
  public long totalTokens() {
    return totalTokens;
  }

  /** @return true when the provider reported a usage block (any half is non-zero) */
  public boolean isReported() {
    return promptTokens > 0 || completionTokens > 0 || totalTokens > 0;
  }

  @Override
  public String toString() {
    return "LlmUsage{prompt="
        + promptTokens
        + ", completion="
        + completionTokens
        + ", total="
        + totalTokens
        + "}";
  }
}
