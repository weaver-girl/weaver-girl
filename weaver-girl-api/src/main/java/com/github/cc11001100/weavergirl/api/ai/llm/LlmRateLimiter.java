package com.github.cc11001100.weavergirl.api.ai.llm;

/**
 * A bounded rate limiter and consecutive-failure breaker in front of the model endpoint.
 *
 * <p>Two protections a deployment needs before it points an agent at a paid endpoint:
 *
 * <ul>
 *   <li><b>A rate cap.</b> At most {@code permitsPerWindow} calls start in any {@code windowMs};
 *       the excess is refused locally instead of billed. A permit is a <em>call</em>, not an
 *       attempt, so the client's own retries do not each consume one.
 *   <li><b>A breaker.</b> After {@code openAfterFailures} consecutive failed calls, every further
 *       call is refused for {@code cooldownMs}. One successful call closes it again. This is what
 *       stops a dead endpoint from costing the full retry budget on every request.
 *   <li><b>A token budget.</b> At most {@code tokensPerWindow} tokens, as the provider reports
 *       them, may be spent in any {@code windowMs}. The call that would exceed the remaining
 *       budget is refused before it is placed, so one oversized prompt cannot spend the window.
 *
 * <p>Thread-safe: every method is a short synchronized section, and a model call is orders of
 * magnitude longer than the lock. A {@link Gate#tryAcquire()} answers a boolean rather than
 * throwing, so the client can turn a refusal into one non-retryable {@link LlmException}.
 *
 * @since 1.2.0
 */
public final class LlmRateLimiter {

  private final int permitsPerWindow;
  private final long windowMs;
  private final int openAfterFailures;
  private final long cooldownMs;
  private final long tokensPerWindow;

  private final Object lock = new Object();
  private long windowStartedAt;
  private int permitsUsedInWindow;
  private int consecutiveFailures;
  private long openUntil;
  private long tokensUsedInWindow;

  /**
   * Creates a limiter.
   *
   * @param permitsPerWindow how many calls may start in one window; a non-positive value allows
   *     unlimited calls
   * @param windowMs the window length in milliseconds; a non-positive value is treated as one
   *     second
   * @param openAfterFailures consecutive failures before the breaker opens; a non-positive value
   *     never opens it
   * @param cooldownMs how long the breaker stays open; a non-positive value is treated as one
   *     minute
   */
  public LlmRateLimiter(int permitsPerWindow, long windowMs, int openAfterFailures, long cooldownMs) {
    this(permitsPerWindow, windowMs, openAfterFailures, cooldownMs, 0);
  }

  /**
   * Creates a limiter with a token budget.
   *
   * @param permitsPerWindow how many calls may start in one window; a non-positive value allows
   *     unlimited calls
   * @param windowMs the window length in milliseconds; a non-positive value is treated as one
   *     second
   * @param openAfterFailures consecutive failures before the breaker opens; a non-positive value
   *     never opens it
   * @param cooldownMs how long the breaker stays open; a non-positive value is treated as one
   *     minute
   * @param tokensPerWindow how many tokens may be spent in one window; a non-positive value lifts
   *     the budget
   */
  public LlmRateLimiter(
      int permitsPerWindow,
      long windowMs,
      int openAfterFailures,
      long cooldownMs,
      long tokensPerWindow) {
    this.permitsPerWindow = permitsPerWindow;
    this.windowMs = windowMs > 0 ? windowMs : 1000L;
    this.openAfterFailures = openAfterFailures;
    this.cooldownMs = cooldownMs > 0 ? cooldownMs : 60_000L;
    this.tokensPerWindow = Math.max(0, tokensPerWindow);
  }

  /**
   * The token budget, or 0 when none applies.
   *
   * @return the budget
   */
  public long tokensPerWindow() {
    return tokensPerWindow;
  }

  /**
   * Spends the call's reported usage against the token budget.
   *
   * <p>A provider's report can only be charged after the call, so an oversized single reply still
   * lands in this window; the next window is what the budget actually guards. A call the caller
   * knows the size of should {@link #tryReserveTokens(long)} before it is placed.
   *
   * @param usage the usage the provider reported, or null
   */
  public void recordUsage(LlmUsage usage) {
    if (usage == null || tokensPerWindow <= 0) {
      return;
    }
    synchronized (lock) {
      rollWindowIfElapsed(System.currentTimeMillis());
      tokensUsedInWindow += usage.totalTokens();
    }
  }

  /**
   * Refuses a call whose estimated cost would exceed the remaining budget, charging it up front
   * so two concurrent callers cannot each see the same headroom.
   *
   * <p>This is advisory: the provider's actual usage is charged at {@link #recordUsage} instead of
   * the estimate, so a caller passing the exact prompt size gets an accurate budget.
   *
   * @param estimatedTokens the tokens the call is expected to spend; a non-positive value asks
   *     only for the current headroom check without charging
   * @return true when the tokens were reserved; false when the budget has no room
   */
  public boolean tryReserveTokens(long estimatedTokens) {
    if (tokensPerWindow <= 0) {
      return true;
    }
    synchronized (lock) {
      long now = System.currentTimeMillis();
      rollWindowIfElapsed(now);
      if (estimatedTokens <= 0) {
        return tokensUsedInWindow < tokensPerWindow;
      }
      if (tokensUsedInWindow + estimatedTokens > tokensPerWindow) {
        return false;
      }
      tokensUsedInWindow += estimatedTokens;
      return true;
    }
  }

  /**
   * Replaces an estimate reserved for a call with the provider's reported usage.
   *
   * <p>Used after a call the caller reserved for: the exact number replaces the estimate, so a
   * caller that guessed high does not lose the difference to the window.
   *
   * @param estimatedTokens the amount reserved before the call
   * @param reported the usage the provider reported, or null to charge only the estimate
   */
  public void settleTokens(long estimatedTokens, LlmUsage reported) {
    if (tokensPerWindow <= 0) {
      return;
    }
    synchronized (lock) {
      rollWindowIfElapsed(System.currentTimeMillis());
      tokensUsedInWindow -= Math.max(0, estimatedTokens);
      if (tokensUsedInWindow < 0) {
        tokensUsedInWindow = 0;
      }
      tokensUsedInWindow += reported == null ? Math.max(0, estimatedTokens) : reported.totalTokens();
    }
  }

  /** Starts a fresh window when {@code now} is past it, before any counter is read or changed. */
  private void rollWindowIfElapsed(long now) {
    if (now - windowStartedAt >= windowMs) {
      windowStartedAt = now;
      permitsUsedInWindow = 0;
      tokensUsedInWindow = 0;
    }
  }

  /**
   * Whether a call may start now.
   *
   * <p>When the breaker is open this answers {@code false} without consuming a permit. When the
   * breaker is closed it consumes one permit if the window has room. A caller that does not place
   * the call after being admitted should {@link #refund()}.
   *
   * @return true when a call may proceed
   */
  public boolean tryAcquire() {
    synchronized (lock) {
      long now = System.currentTimeMillis();
      if (now < openUntil) {
        return false;
      }
      if (openUntil != 0L) {
        // Cooldown elapsed: close the breaker and let the half-open probe consume a permit.
        openUntil = 0L;
        consecutiveFailures = 0;
      }
      rollWindowIfElapsed(now);
      if (permitsPerWindow > 0) {
        if (permitsUsedInWindow >= permitsPerWindow) {
          return false;
        }
        permitsUsedInWindow++;
      }
      return true;
    }
  }

  /**
   * Returns the permit of a call that was admitted but did not start.
   *
   * <p>Used when the endpoint turns out to be unconfigurable between the admission and the call,
   * so a permit is not lost to a request that never happened.
   */
  public void refund() {
    synchronized (lock) {
      if (permitsPerWindow > 0 && permitsUsedInWindow > 0) {
        permitsUsedInWindow--;
      }
    }
  }

  /**
   * Records the outcome of a call that was admitted.
   *
   * <p>A success closes the breaker; a failure counts toward it and opens it after
   * {@code openAfterFailures} in a row.
   *
   * @param success whether the call produced a reply
   */
  public void record(boolean success) {
    synchronized (lock) {
      if (success) {
        consecutiveFailures = 0;
        openUntil = 0L;
        return;
      }
      if (openAfterFailures > 0 && ++consecutiveFailures >= openAfterFailures) {
        openUntil = System.currentTimeMillis() + cooldownMs;
      }
    }
  }

  /**
   * A diagnostic snapshot for a status response.
   *
   * @return a one-line description
   */
  public String describe() {
    synchronized (lock) {
      long now = System.currentTimeMillis();
      return "LlmRateLimiter{permits="
          + (permitsPerWindow > 0 ? permitsPerWindow + "/" + windowMs + "ms" : "unlimited")
          + ", usedInWindow="
          + permitsUsedInWindow
          + ", tokens="
          + (tokensPerWindow > 0 ? tokensUsedInWindow + "/" + tokensPerWindow : "unlimited")
          + ", failures="
          + consecutiveFailures
          + ", openForMs="
          + (now < openUntil ? openUntil - now : 0)
          + "}";
    }
  }
}
