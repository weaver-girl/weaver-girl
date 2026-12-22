package com.github.cc11001100.weavergirl.api.taint;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher;
import com.github.cc11001100.weavergirl.api.util.ThreadStacks;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Publishes taint findings on the public {@link InterceptorEventPublisher} path (listeners and
 * active exporters). Subscribers see {@code source}, {@code sink}, {@code argument}, the half-open
 * {@code start}/{@code end} of that slice inside the argument, and the application frame that
 * reached the sink ({@code callerClass}, {@code callerMethod}, {@code callerLine}).
 *
 * @since 1.0.0
 */
public final class TaintFindings {

  public static final String EVENT_TYPE = "iast-finding";

  private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);

  private TaintFindings() {}

  public static void install() {
    if (!INSTALLED.compareAndSet(false, true)) {
      return;
    }
    TaintBridge.addObserver(
        new TaintBridge.SinkObserver() {
          @Override
          public void onFinding(
              String sourceLabel, String sinkKind, String argument, int start, int end) {
            StackTraceElement caller = callerFrame();
            InterceptorEvent.Builder event =
                InterceptorEvent.builder()
                    .type(EVENT_TYPE)
                    .plugin("iast")
                    .className(caller != null ? caller.getClassName() : sinkKind)
                    .methodName(caller != null ? caller.getMethodName() : sinkKind)
                    .attribute("source", sourceLabel)
                    .attribute("sink", sinkKind)
                    .attribute("argument", argument)
                    .attribute("start", Integer.toString(start))
                    .attribute("end", Integer.toString(end));
            if (caller != null) {
              event
                  .attribute("callerClass", caller.getClassName())
                  .attribute("callerMethod", caller.getMethodName())
                  .attribute("callerLine", Integer.toString(caller.getLineNumber()));
            }
            InterceptorEventPublisher.getInstance().publish(event.build());
          }
        });
  }

  /**
   * The application frame that reached the sink.
   *
   * <p>The skip rules (the base's own machinery, reflection hops, JDK classes) live in
   * {@link ThreadStacks}, the single reader every presenter shares; a product's own walk applies
   * the same rules with {@link ThreadStacks#isInfrastructure(String)}. One capture serves any
   * further view a caller needs.
   */
  private static StackTraceElement callerFrame() {
    return ThreadStacks.externalCaller(null);
  }
}
