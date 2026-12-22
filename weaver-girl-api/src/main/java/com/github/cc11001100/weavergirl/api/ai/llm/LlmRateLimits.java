package com.github.cc11001100.weavergirl.api.ai.llm;

/**
 * A call limit shared by every model caller in the process.
 *
 * <p>{@link LlmRateLimiter} is per client, but several features may each build their own client
 * (a hook command, a triage pipeline, a product engine). A deployment that pays per call wants,
 * and a deployment protecting a shared quota needs, one cap across all of them. The installers
 * put their clients behind this process-wide slot; a client constructed without the argument is
 * uncapped.
 *
 * <p>The holder is deliberately small and does not impose its own policy: it holds one
 * {@link LlmRateLimiter} that every client asks. Installing a new one replaces the previous cap
 * for clients that read it, which is how a config reload takes effect without rebuilding clients.
 *
 * @since 1.2.0
 */
public final class LlmRateLimits {

  private static volatile LlmRateLimiter shared;

  private LlmRateLimits() {}

  /**
   * Installs the cap every client should honor, replacing the previous one.
   *
   * @param limiter the cap, or null to lift every cap
   */
  public static void install(LlmRateLimiter limiter) {
    shared = limiter;
  }

  /**
   * The installed cap.
   *
   * @return the limiter, or null when no cap applies
   */
  public static LlmRateLimiter get() {
    return shared;
  }

  /** Lifts the cap. For a detach, or for tests. */
  public static void clear() {
    shared = null;
  }
}
