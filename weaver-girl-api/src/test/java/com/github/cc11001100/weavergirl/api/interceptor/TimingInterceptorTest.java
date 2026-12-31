package com.github.cc11001100.weavergirl.api.interceptor;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventListener;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Timing only publishes when a call is slow or throws, and never across threads. */
class TimingInterceptorTest {

  private final List<InterceptorEvent> events = new ArrayList<>();
  private final InterceptorEventListener listener = events::add;

  @BeforeEach
  void listen() {
    InterceptorEventPublisher.getInstance().addListener(listener);
  }

  @AfterEach
  void silence() {
    InterceptorEventPublisher.getInstance().removeListener(listener);
  }

  @Test
  void aFastCallPublishesNothing() {
    TimingInterceptor interceptor = interceptor(60_000);

    interceptor.before(invocation(null));
    interceptor.after(invocation(null));

    assertTrue(events.isEmpty());
  }

  @Test
  void aSlowCallPublishesItsDuration() {
    TimingInterceptor interceptor = interceptor(0);

    interceptor.before(invocation(null));
    interceptor.after(invocation(null));

    assertEquals(1, events.size());
    assertEquals("slow", events.get(0).getType());
    assertEquals("orders", events.get(0).getPlugin());
    assertTrue(events.get(0).getDurationMs() >= 0);
  }

  @Test
  void anExceptionPublishesTheErrorAndClearsTheTimer() {
    TimingInterceptor interceptor = interceptor(0);
    interceptor.before(invocation(null));

    interceptor.onException(invocation(new IllegalStateException("db down")));

    assertEquals(1, events.size());
    assertEquals("error", events.get(0).getType());
    assertEquals("db down", events.get(0).getAttributes().get("error"));

    interceptor.after(invocation(null));
    assertEquals(1, events.size(), "the timer must not survive the exception");
  }

  @Test
  void anExceptionWithoutAThrowableStillPublishes() {
    TimingInterceptor interceptor = interceptor(0);

    interceptor.onException(invocation(null));

    assertEquals("", events.get(0).getAttributes().get("error"));
  }

  @Test
  void afterWithoutBeforeRecordsNothing() {
    interceptor(0).after(invocation(null));

    assertTrue(events.isEmpty());
  }

  @Test
  void nestedCallsEachPublishTheirOwnDuration() {
    // One shared TimingInterceptor serves every woven method of a plugin, and a real call often
    // traverses several woven hops (a connection's dispatch delegating to the base class's
    // dispatch). The inner hop must not overwrite and then clear the outer hop's start time: with a
    // single ThreadLocal slot the outer after() reads null and silently publishes nothing.
    TimingInterceptor interceptor = interceptor(0);
    MethodInvocation outer = invocation(null);
    MethodInvocation inner = invocation(null);

    interceptor.before(outer);
    interceptor.before(inner);
    interceptor.after(inner);

    assertEquals(1, events.size(), "the inner hop reports itself");
    assertEquals("place", events.get(0).getMethodName());

    interceptor.after(outer);

    assertEquals(2, events.size(), "the outer hop must still report after the inner one finished");
  }

  @Test
  void anInnerExceptionLeavesTheOuterTimerIntact() {
    TimingInterceptor interceptor = interceptor(0);
    MethodInvocation outer = invocation(null);
    MethodInvocation inner = invocation(null);

    interceptor.before(outer);
    interceptor.before(inner);
    interceptor.onException(invocation(new IllegalStateException("inner")));
    interceptor.after(outer);

    assertEquals(2, events.size());
    assertEquals("error", events.get(0).getType());
    assertEquals("slow", events.get(1).getType(), "the outer call still reports its own duration");
  }

  @Test
  void thresholdIsExposed() {
    assertEquals(250, interceptor(250).getThresholdMs());
  }

  @Test
  void slowLogRunsOnceBeforeTheEventAndDoesNotSuppressIt() {
    List<Long> logged = new ArrayList<>();
    TimingInterceptor interceptor =
        TimingInterceptor.builder("orders", "slow", "error", 0).slowLog((inv, ms) -> logged.add(ms)).
            build();

    interceptor.before(invocation(null));
    interceptor.after(invocation(null));

    assertEquals(1, logged.size(), "the slow callback runs once per slow call");
    assertEquals(1, events.size(), "the callback must not swallow the event");
  }

  @Test
  void slowLogIsNotCalledForAFAstCall() {
    List<Long> logged = new ArrayList<>();
    TimingInterceptor interceptor =
        TimingInterceptor.builder("orders", "slow", "error", 60_000)
            .slowLog((inv, ms) -> logged.add(ms))
            .build();

    interceptor.before(invocation(null));
    interceptor.after(invocation(null));

    assertTrue(logged.isEmpty());
    assertTrue(events.isEmpty());
  }

  @Test
  void errorLogSeesTheThrowableAndTheEventStillPublishes() {
    List<Throwable> logged = new ArrayList<>();
    TimingInterceptor interceptor =
        TimingInterceptor.builder("orders", "slow", "error", 0)
            .errorLog((inv, thrown) -> logged.add(thrown))
            .build();

    interceptor.onException(invocation(new IllegalStateException("db down")));

    assertEquals(1, logged.size());
    assertEquals("db down", logged.get(0).getMessage());
    assertEquals(1, events.size());
  }

  private static TimingInterceptor interceptor(long thresholdMs) {
    return new TimingInterceptor("orders", "slow", "error", thresholdMs);
  }

  private static MethodInvocation invocation(Throwable thrown) {
    MethodInvocation invocation =
        new MethodInvocation(TimingInterceptorTest.class, "place", null, new Object[0]);
    invocation.setThrowable(thrown);
    return invocation;
  }
}
