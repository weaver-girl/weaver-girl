package com.github.cc11001100.weavergirl.core.vthread;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.github.cc11001100.weavergirl.api.context.ThreadContext;
import com.github.cc11001100.weavergirl.api.taint.Taint;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * The per-task assertions the 100,000-thread probe makes, at a size a unit test can afford.
 *
 * <p>Two reasons this exists separately from {@link VirtualThreadProbe}:
 *
 * <ol>
 *   <li>the probe needs JDK 21, and the default build runs on JDK 17. Here the virtual threads are
 *       <em>skipped</em> with a message instead of failing, which is the property the gate's
 *       fallback relies on;
 *   <li>the probe proves the numbers at scale; this proves the <em>rules</em> — one scope id per
 *       task, the context value visible inside and gone after {@code clear()}, the main thread left
 *       clean — close to the assertion, so a regression names the rule that broke.
 * </ol>
 *
 * <p>Written for {@code --release 8} like every other test class here, so virtual threads go
 * through reflection and this file compiles on the JDK 8 API surface.
 *
 * @since 1.2.0
 */
class VirtualThreadScopeTest {

  private static final int TASKS = 2_000;
  private static final String CONTEXT_KEY = "vt-unit-index";

  @Test
  void everyTaskGetsOneScopeAndOneContextValue() throws Exception {
    ThreadAccess virtualThreads = ThreadAccess.loadOrSkip();
    Set<Long> scopeIds = java.util.Collections.newSetFromMap(new ConcurrentHashMap<Long, Boolean>());
    AtomicLong failures = new AtomicLong();
    AtomicInteger visible = new AtomicInteger();
    AtomicInteger cleared = new AtomicInteger();
    AtomicInteger virtual = new AtomicInteger();
    AtomicLong hookCalls = new AtomicLong();
    CountDownLatch done = new CountDownLatch(TASKS);
    AtomicReference<Throwable> firstFailure = new AtomicReference<>();

    for (int i = 0; i < TASKS; i++) {
      final int index = i;
      virtualThreads.start(() -> {
        boolean scopeOpen = false;
        try {
          if (virtualThreads.isVirtual(Thread.currentThread())) {
            virtual.incrementAndGet();
          }
          Taint.openScope();
          scopeOpen = true;
          long id = Taint.currentScopeId();
          if (id == 0L || !scopeIds.add(id)) {
            failures.incrementAndGet();
          }
          ThreadContext.put(CONTEXT_KEY, index);
          if (Integer.valueOf(index).equals(ThreadContext.get(CONTEXT_KEY))) {
            visible.incrementAndGet();
          }
          hookCalls.addAndGet(callWovenMethod());
          ThreadContext.clear();
          if (ThreadContext.get(CONTEXT_KEY) == null) {
            cleared.incrementAndGet();
          }
          Taint.closeScope();
          scopeOpen = false;
          if (Taint.hasScope()) {
            failures.incrementAndGet();
          }
        } catch (Throwable t) {
          firstFailure.compareAndSet(null, t);
          failures.incrementAndGet();
        } finally {
          if (scopeOpen) {
            Taint.closeScope();
          }
          done.countDown();
        }
      });
    }

    if (!done.await(2, TimeUnit.MINUTES)) {
      throw new AssertionError("only " + (TASKS - done.getCount()) + " of " + TASKS
          + " virtual-thread tasks finished");
    }
    Throwable failure = firstFailure.get();
    if (failure != null) {
      throw new AssertionError("a virtual-thread task failed: " + failure, failure);
    }
    assertEquals(0, failures.get(), "every task must close its scope and keep exactly one id");
    assertEquals(TASKS, scopeIds.size(), "one distinct scope id per task");
    assertEquals(TASKS, visible.get(), "the context value must be visible inside the task");
    assertEquals(TASKS, cleared.get(), "clear() must remove the context value");
    assertEquals(TASKS, virtual.get(), "every task must have run on a virtual thread");
    assertEquals(TASKS, hookCalls.get(), "the woven method must report its call count");
    assertFalse(Taint.hasScope(), "the main thread must have no scope");
    assertNull(ThreadContext.get(CONTEXT_KEY), "the main thread must have no value");
  }

  /**
   * {@code VtTarget.work} is the woven class; here the hook is not installed (this test runs in the
   * default suite, where the agent's definitions are whatever other tests left), so the call is
   * counted by the test itself. That keeps the rule under test independent of weaving.
   */
  private static long callWovenMethod() throws Exception {
    Class<?> type = Class.forName("com.example.vthread.VtTarget", true,
        VirtualThreadScopeTest.class.getClassLoader());
    Object target = type.getDeclaredConstructor().newInstance();
    Object result = type.getMethod("work", String.class).invoke(target, "unit");
    return "worked:unit".equals(result) ? 1L : 0L;
  }

  /** The reflection for a Java 21 virtual thread; skips the test on a VM that has none. */
  private static final class ThreadAccess {
    private final java.lang.reflect.Method startVirtualThread;
    private final java.lang.reflect.Method isVirtual;

    private ThreadAccess(java.lang.reflect.Method startVirtualThread,
        java.lang.reflect.Method isVirtual) {
      this.startVirtualThread = startVirtualThread;
      this.isVirtual = isVirtual;
    }

    static ThreadAccess loadOrSkip() {
      try {
        return new ThreadAccess(
            Thread.class.getMethod("startVirtualThread", Runnable.class),
            Thread.class.getMethod("isVirtual"));
      } catch (NoSuchMethodException noVirtualThreads) {
        return Assumptions.abort("this VM has no virtual threads (JDK "
            + System.getProperty("java.version") + "); the JDK 21 gate measures the real cost");
      }
    }

    void start(Runnable task) throws Exception {
      startVirtualThread.invoke(null, task);
    }

    boolean isVirtual(Thread thread) throws Exception {
      return (Boolean) isVirtual.invoke(thread);
    }
  }
}
