package com.github.cc11001100.weavergirl.api.event;

import com.github.cc11001100.weavergirl.api.exporter.ExporterRegistry;
import com.github.cc11001100.weavergirl.api.tracing.SpanContext;
import com.github.cc11001100.weavergirl.api.tracing.Tracer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Publisher for interceptor events. Allows plugins to emit structured events that can be consumed
 * by registered listeners for metrics export, trace propagation, structured logging, etc.
 *
 * <p>Thread-safe. Listeners are invoked synchronously on the calling thread (the intercepted
 * method's thread). Keep listener implementations fast and non-blocking.
 *
 * <p>Usage in a plugin:
 *
 * <pre>
 * InterceptorEventPublisher.getInstance().publish(
 *     InterceptorEvent.builder()
 *         .type("slow-query")
 *         .plugin("jdbc")
 *         .className(inv.getTargetClass().getSimpleName())
 *         .methodName(inv.getMethodName())
 *         .durationMs(elapsedMs)
 *         .attribute("sql", sql)
 *         .build()
 * );
 * </pre>
 *
 * @since 1.0.0
 */
public class InterceptorEventPublisher {

  private static final int MAX_HISTORY = 500;
  private static final InterceptorEventPublisher INSTANCE = new InterceptorEventPublisher();

  private final CopyOnWriteArrayList<InterceptorEventListener> listeners =
      new CopyOnWriteArrayList<>();
  /**
   * Recent events, bounded. A CopyOnWriteArrayList here copied its whole backing array on every
   * add and again on every {@code remove(0)}, so publishing N lifecycle events (a bulk registration
   * of N pointcuts) paid O(N * MAX_HISTORY). A synchronized ArrayDeque appends and evicts in O(1),
   * which is what keeps the publisher off the registration hot path.
   */
  private final java.util.Deque<InterceptorEvent> history =
      new java.util.ArrayDeque<>(MAX_HISTORY);
  private final Object historyLock = new Object();

  private InterceptorEventPublisher() {}

  /**
   * Returns the singleton publisher instance.
   *
   * @return the shared publisher, never null
   */
  public static InterceptorEventPublisher getInstance() {
    return INSTANCE;
  }

  /** Add a listener for interceptor events. */
  public void addListener(InterceptorEventListener listener) {
    listeners.add(listener);
  }

  /** Remove a listener. */
  public void removeListener(InterceptorEventListener listener) {
    listeners.remove(listener);
  }

  /** Get all registered listeners. */
  public List<InterceptorEventListener> getListeners() {
    return Collections.unmodifiableList(listeners);
  }

  /** Get the number of registered listeners. */
  public int getListenerCount() {
    return listeners.size();
  }

  /** Record an event to local history for observability endpoints. */
  private void recordHistory(InterceptorEvent event) {
    synchronized (historyLock) {
      history.addLast(event);
      while (history.size() > MAX_HISTORY) {
        history.removeFirst();
      }
    }
  }

  /** Get recent event history, most recent last. */
  public List<InterceptorEvent> getHistory() {
    synchronized (historyLock) {
      return Collections.unmodifiableList(new ArrayList<>(history));
    }
  }

  /** Clear all recorded event history. */
  public void clearHistory() {
    synchronized (historyLock) {
      history.clear();
    }
  }

  /**
   * Publish an event to all registered listeners and active exporters. If a listener or exporter
   * throws an exception, it is printed to stderr but does not prevent other consumers from
   * receiving the event.
   *
   * @param event the event to publish
   */
  public void publish(InterceptorEvent event) {
    if (event == null) {
      return;
    }
    event = stampActiveSpan(event);
    // Governance runs first: a transformer can redact or drop the event before any listener,
    // exporter or the history sees it.
    // publish() runs inside interceptor callbacks (the hot path). A transformer, listener or
    // exporter that throws must not propagate into the target application, and must not be caught
    // as Exception only: an Error (OOM, StackOverflow, a broken plugin) is exactly what must be
    // contained here too. Each stage is isolated independently so one failing consumer does not
    // stop the others.
    try {
      event = EventTransformers.transform(event);
    } catch (Throwable t) {
      System.err.println("[weaver-girl] Event transformer threw: " + t.getMessage());
      return;
    }
    if (event == null) {
      return;
    }
    try {
      recordHistory(event);
    } catch (Throwable t) {
      System.err.println("[weaver-girl] Event history threw: " + t.getMessage());
    }
    for (InterceptorEventListener listener : listeners) {
      try {
        listener.onEvent(event);
      } catch (Throwable t) {
        System.err.println("[weaver-girl] Event listener threw exception: " + t.getMessage());
      }
    }
    try {
      ExporterRegistry.exportEvent(event);
    } catch (Throwable t) {
      System.err.println("[weaver-girl] ExporterRegistry threw exception: " + t.getMessage());
    }
  }

  /**
   * Attach the span that is current on this thread. Plugins do not copy trace ids themselves. With
   * no current span the event is left as published: an entry-point plugin (trace-correlation) that
   * generates and writes its own {@code traceId} before opening the span, or one that publishes
   * during cleanup after the span ended, keeps the id it deliberately recorded. Stripping it would
   * erase the only correlation such an event has.
   */
  static InterceptorEvent stampActiveSpan(InterceptorEvent event) {
    SpanContext span = Tracer.getCurrentSpan();
    if (span == null || span.getTraceId() == null || span.getSpanId() == null) {
      return event;
    }
    return event.withTrace(span.getTraceId(), span.getSpanId());
  }
}
