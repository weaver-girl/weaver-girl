package com.github.cc11001100.weavergirl.api.ai;

/**
 * Marks a thread as belonging to the agent itself, so the woven advice skips it.
 *
 * <p>The AI worker pool is the case this exists for: a judgement runs outside any interceptor
 * callback, so the advice's re-entrancy guard does not see it. A model call that touches a class a
 * product hook observes (the JDK HTTP client, a datasource, a logger) would be intercepted, and could
 * reach AI again — a feedback loop that costs a model call each round. The worker marks its thread
 * for the duration of the task, and {@code InterceptorHolder.isAgentInternalThread()} lets the
 * advice skip that joint point.
 *
 * <p>The mark lives here, in the API, because the pool runs in the API module while the advice reads
 * it from core; both are parent-first, so they share one slot. A thread that is not marked pays one
 * thread-local read.
 *
 * @since 1.2.0
 */
public final class AiThreads {

  private static final ThreadLocal<Boolean> INTERNAL = new ThreadLocal<Boolean>();

  private AiThreads() {}

  /**
   * Marks the current thread as agent-internal for a task's duration.
   *
   * @return a scope that clears the mark when closed
   */
  public static Scope enterInternalThread() {
    return new Scope(INTERNAL.get() != null);
  }

  /** The mark's lifetime, closed by try-with-resources; nested scopes restore only the outermost. */
  public static final class Scope implements AutoCloseable {
    private final boolean wasMarked;

    private Scope(boolean wasMarked) {
      this.wasMarked = wasMarked;
      INTERNAL.set(Boolean.TRUE);
    }

    /** Clears the mark unless an enclosing scope had already set it. */
    @Override
    public void close() {
      if (!wasMarked) {
        INTERNAL.remove();
      }
    }
  }

  /**
   * Whether the current thread is marked agent-internal.
   *
   * @return true when the advice must skip this thread
   */
  public static boolean isInternalThread() {
    return INTERNAL.get() != null;
  }
}
