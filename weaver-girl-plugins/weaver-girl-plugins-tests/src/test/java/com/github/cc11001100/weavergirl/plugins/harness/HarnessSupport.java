package com.github.cc11001100.weavergirl.plugins.harness;

import com.github.cc11001100.weavergirl.api.context.ThreadContext;
import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventListener;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher;
import com.github.cc11001100.weavergirl.api.tracing.Tracer;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;

/**
 * Shared plumbing for the {@code PluginTestHarness} end-to-end tests.
 *
 * <p>Every test installs a real plugin, weaves a real class the plugin's pointcut selects, runs the
 * call, and asserts on an {@link InterceptorEvent} the interceptor published. That is a different
 * claim from a matcher-string assertion: the event can only exist if the weaver replaced the method
 * body and the inlined advice reached the interceptor.
 *
 * <p>The harness owns the JVM's interceptor registry while it is open, so each test opens its own
 * (in a try-with-resources block) and nothing is shared between them.
 */
abstract class HarnessSupport {

  /** Every event published while this instance is listening, in publication order. */
  private final List<InterceptorEvent> events = new ArrayList<InterceptorEvent>();
  private final InterceptorEventListener listener = events::add;

  @BeforeEach
  void resetEvents() {
    events.clear();
    InterceptorEventPublisher.getInstance().clearHistory();
    InterceptorEventPublisher.getInstance().addListener(listener);
    // Thread-scoped tracing state is process-wide, not per-harness: a previous test class can
    // leave a span or a bridged traceId behind, and the advice then injects it into the MDC of
    // this call. Clearing it is isolation, not the behaviour under test.
    Tracer.clearCurrentSpan();
    ThreadContext.remove("traceId");
    ThreadContext.remove("spanId");
    org.slf4j.MDC.clear();
  }

  @AfterEach
  void removeListener() {
    InterceptorEventPublisher.getInstance().removeListener(listener);
    Tracer.clearCurrentSpan();
    ThreadContext.remove("traceId");
    ThreadContext.remove("spanId");
    org.slf4j.MDC.clear();
  }

  /**
   * Opens a harness, aborting the test rather than failing it when the JVM forbids self-attachment
   * (a security manager, or {@code -XX:-EnableDynamicAgentLoading} on JDK 21+).
   */
  PluginTestHarness harness() {
    try {
      return PluginTestHarness.create();
    } catch (IllegalStateException attachFailure) {
      Assumptions.abort("Byte Buddy self-attach unavailable: " + attachFailure);
      throw attachFailure;
    }
  }

  /** Every event the named plugin published. */
  List<InterceptorEvent> eventsOfPlugin(String pluginName) {
    List<InterceptorEvent> matches = new ArrayList<InterceptorEvent>();
    for (InterceptorEvent event : events) {
      if (pluginName.equals(event.getPlugin())) {
        matches.add(event);
      }
    }
    return matches;
  }

  /** The first event with the given plugin and type, or null. */
  InterceptorEvent event(String pluginName, String type) {
    for (InterceptorEvent event : eventsOfPlugin(pluginName)) {
      if (type.equals(event.getType())) {
        return event;
      }
    }
    return null;
  }

  /** The first event with the given plugin, type, and attribute value, or null. */
  InterceptorEvent event(
      String pluginName, String type, String attributeName, String attributeValue) {
    for (InterceptorEvent event : eventsOfPlugin(pluginName)) {
      if (type.equals(event.getType())
          && attributeValue.equals(event.getAttributes().get(attributeName))) {
        return event;
      }
    }
    return null;
  }

  /** The first event with the given plugin, type, and intercepted method name, or null. */
  InterceptorEvent eventOfMethod(String pluginName, String type, String methodName) {
    for (InterceptorEvent event : eventsOfPlugin(pluginName)) {
      if (type.equals(event.getType()) && methodName.equals(event.getMethodName())) {
        return event;
      }
    }
    return null;
  }

  /**
   * A readable dump of everything that was published, for assertion messages.
   *
   * <p>Registration is itself published ({@code weaver-girl.lifecycle.registry} / {@code register}),
   * so the dump keeps the plugin and type on every line: a caller filters by plugin and type, never
   * by count, and the failure message then shows both the real event and the registration noise
   * that a count-based assertion would have mistaken for it.
   */
  String record() {
    StringBuilder text = new StringBuilder();
    for (InterceptorEvent event : events) {
      text.append(event.getPlugin())
          .append(" -> ")
          .append(event.getType())
          .append(" on ")
          .append(event.getClassName())
          .append('.')
          .append(event.getMethodName())
          .append(' ')
          .append(event.getAttributes())
          .append('\n');
    }
    return text.length() == 0 ? "<no events>" : text.toString();
  }
}
