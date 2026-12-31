package com.github.cc11001100.weavergirl.api.interceptor;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher;
import java.util.ArrayDeque;
import java.util.function.BiConsumer;

/**
 * An interceptor that times one call and publishes an event when it runs longer than a threshold or
 * throws.
 *
 * <p>Most instrumentation plugins do exactly this and nothing else, so the timing, the threshold
 * check and the event shape live here once instead of being copied into every plugin. A plugin keeps
 * its own logging; this class only measures and reports, which is why it has no logger of its own.
 * Plugins that wanted that logging inline (for example a {@code [SLOW-CAFFEINE]} warning with a
 * truncated key) pass it in as a callback through {@link Builder}: it runs at the same moment, and
 * the event is still published exactly once.
 *
 * <p>The start times are held in a per-thread stack, so a call that begins on one thread and ends on
 * another records nothing rather than a wrong duration.
 *
 * <p><b>One instance serves every hop of a call.</b> A plugin registers one interceptor for all of
 * its join points, and a real call often traverses several woven hops (Lettuce's connection
 * {@code dispatch} delegating to the base class's {@code dispatch}; a Kafka send that re-enters a
 * sized/deduplicated send). A single start slot made the inner hop overwrite the outer hop's start
 * and then clear it on the way out, so the outer hop's {@code after} read no start and silently
 * published nothing — the outer call, which is the one that actually spans the work, was invisible
 * in the event stream while the inner one was reported. The stack keeps one start per open hop, so
 * each hop reports its own duration.
 *
 * @since 1.0.0
 */
public class TimingInterceptor implements Interceptor {

  private final String plugin;
  private final String slowType;
  private final String errorType;
  private final long thresholdMs;
  private final BiConsumer<MethodInvocation, Long> slowLog;
  private final BiConsumer<MethodInvocation, Throwable> errorLog;
  // Per-thread stack of start nano-times: one entry per open call. Null when no call is open, and
  // removed on the outermost exit so a thread that stops calling leaks nothing.
  private final ThreadLocal<ArrayDeque<Long>> startTimes = new ThreadLocal<>();

  /**
   * @param plugin the plugin name recorded on every event
   * @param slowType the event type published when a call exceeds the threshold
   * @param errorType the event type published when a call throws
   * @param thresholdMs the duration, in milliseconds, at or above which a call is reported as slow
   */
  public TimingInterceptor(String plugin, String slowType, String errorType, long thresholdMs) {
    this(plugin, slowType, errorType, thresholdMs, null, null);
  }

  private TimingInterceptor(
      String plugin,
      String slowType,
      String errorType,
      long thresholdMs,
      BiConsumer<MethodInvocation, Long> slowLog,
      BiConsumer<MethodInvocation, Throwable> errorLog) {
    this.plugin = plugin;
    this.slowType = slowType;
    this.errorType = errorType;
    this.thresholdMs = thresholdMs;
    this.slowLog = slowLog;
    this.errorLog = errorLog;
  }

  /** A builder for the cases that need plugin-specific logging alongside the timing. */
  public static Builder builder(String plugin, String slowType, String errorType, long thresholdMs) {
    return new Builder(plugin, slowType, errorType, thresholdMs);
  }

  /** The threshold this interceptor reports against, in milliseconds. */
  public long getThresholdMs() {
    return thresholdMs;
  }

  @Override
  public void before(MethodInvocation invocation) {
    ArrayDeque<Long> stack = startTimes.get();
    if (stack == null) {
      stack = new ArrayDeque<>();
      startTimes.set(stack);
    }
    stack.push(System.nanoTime());
  }

  @Override
  public void after(MethodInvocation invocation) {
    Long start = popStart();
    if (start == null) return;
    long elapsedMs = (System.nanoTime() - start) / 1_000_000;
    if (elapsedMs < thresholdMs) return;
    if (slowLog != null) {
      slowLog.accept(invocation, elapsedMs);
    }
    InterceptorEventPublisher.getInstance()
        .publish(
            InterceptorEvent.builder()
                .type(slowType)
                .plugin(plugin)
                .className(invocation.getTargetClass().getSimpleName())
                .methodName(invocation.getMethodName())
                .durationMs(elapsedMs)
                .build());
  }

  /**
   * Pops the innermost open start time on this thread, discarding the slot once no call is left
   * open so a thread that stops being intercepted does not keep a deque alive.
   *
   * @return the start nano-time, or {@code null} when no before callback ran on this thread
   */
  private Long popStart() {
    ArrayDeque<Long> stack = startTimes.get();
    if (stack == null || stack.isEmpty()) {
      return null;
    }
    Long start = stack.pop();
    if (stack.isEmpty()) {
      startTimes.remove();
    }
    return start;
  }

  @Override
  public void onException(MethodInvocation invocation) {
    // Only the failing hop's own start is discarded; an outer hop that has not exited yet keeps
    // its timer and still reports its own duration when it returns.
    popStart();
    Throwable thrown = invocation.getThrowable();
    if (errorLog != null) {
      errorLog.accept(invocation, thrown);
    }
    InterceptorEventPublisher.getInstance()
        .publish(
            InterceptorEvent.builder()
                .type(errorType)
                .plugin(plugin)
                .className(invocation.getTargetClass().getSimpleName())
                .methodName(invocation.getMethodName())
                .attribute("error", thrown != null ? thrown.getMessage() : "")
                .build());
  }

  /** Collects the plugin-specific logging hooks for a {@link TimingInterceptor}. */
  public static final class Builder {
    private final String plugin;
    private final String slowType;
    private final String errorType;
    private final long thresholdMs;
    private BiConsumer<MethodInvocation, Long> slowLog;
    private BiConsumer<MethodInvocation, Throwable> errorLog;

    private Builder(String plugin, String slowType, String errorType, long thresholdMs) {
      this.plugin = plugin;
      this.slowType = slowType;
      this.errorType = errorType;
      this.thresholdMs = thresholdMs;
    }

    /**
     * Runs at the moment a call is found slow, before the event is published.
     *
     * @param slowLog receives the invocation and the measured duration in milliseconds
     */
    public Builder slowLog(BiConsumer<MethodInvocation, Long> slowLog) {
      this.slowLog = slowLog;
      return this;
    }

    /**
     * Runs at the moment a call throws, before the event is published.
     *
     * @param errorLog receives the invocation and the throwable (possibly {@code null})
     */
    public Builder errorLog(BiConsumer<MethodInvocation, Throwable> errorLog) {
      this.errorLog = errorLog;
      return this;
    }

    public TimingInterceptor build() {
      return new TimingInterceptor(plugin, slowType, errorType, thresholdMs, slowLog, errorLog);
    }
  }
}
