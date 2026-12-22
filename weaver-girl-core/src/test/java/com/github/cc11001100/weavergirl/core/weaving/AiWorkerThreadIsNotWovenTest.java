package com.github.cc11001100.weavergirl.core.weaving;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.ai.AiThreads;
import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.core.transformer.WeaverTransformer;
import java.lang.instrument.Instrumentation;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Proves the last step of "call AI from a hook": an AI worker thread is skipped by every woven joint
 * point, so a model call that touches a hooked class cannot be intercepted (the feedback loop the
 * async pool would otherwise close through a JDK HTTP/DB/log hook).
 *
 * <p>This is the end-to-end the AI docs promise and nothing tested: a woven target, a real
 * {@link WeaverTransformer}, and a task that runs on a thread marked the way
 * {@code AiServices.submit} marks its workers.
 */
class AiWorkerThreadIsNotWovenTest {

  /** Counts its own executions, so the test can see whether the hook fired on the worker. */
  public static class WovenTarget {
    static final AtomicInteger hookedCalls = new AtomicInteger();

    public void observedByAi() {
      hookedCalls.incrementAndGet();
    }
  }

  private static Instrumentation instrumentation;
  private DefaultInterceptorRegistry registry;

  @BeforeAll
  static void setUpClass() {
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Exception e) {
      instrumentation = null;
    }
  }

  @BeforeEach
  void setUp() {
    Assumptions.assumeTrue(
        instrumentation != null, "ByteBuddyAgent self-attach not available in this environment");
    registry = new DefaultInterceptorRegistry();
    InterceptorHolder.setRegistry(registry);
    WovenTarget.hookedCalls.set(0);
  }

  @AfterEach
  void tearDown() {
    InterceptorHolder.setRegistry(null);
    if (registry != null) {
      registry.clear();
    }
  }

  @Test
  void aWovenCallOnAnAgentInternalThreadIsNotIntercepted() throws Exception {
    String className =
        "com.github.cc11001100.weavergirl.core.weaving.AiWorkerThreadIsNotWovenTest$WovenTarget";
    final AtomicInteger hookRuns = new AtomicInteger();
    registry.register(
        new InterceptorDefinition(
            "observes-ai-target",
            new Pointcut(ClassMatcher.byName(className), MethodMatcher.byName("observedByAi")),
            new Interceptor() {
              @Override
              public void before(MethodInvocation invocation) {
                hookRuns.incrementAndGet();
              }
            },
            0));

    WeaverTransformer transformer = new WeaverTransformer(registry);
    transformer.setIgnoreAgentClasses(false);
    transformer.install(instrumentation);

    // A plain application thread is intercepted.
    new WovenTarget().observedByAi();
    assertEquals(1, hookRuns.get(), "the hook must fire on an application thread");
    assertEquals(1, WovenTarget.hookedCalls.get());

    // A thread marked the way the AI pool marks its workers is skipped, and the method still runs.
    final CountDownLatch ran = new CountDownLatch(1);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      pool.execute(
          new Runnable() {
            @Override
            public void run() {
              try (AiThreads.Scope mark = AiThreads.enterInternalThread()) {
                new WovenTarget().observedByAi();
              }
              ran.countDown();
            }
          });
      assertTrue(ran.await(5, TimeUnit.SECONDS), "the worker's task must complete");
    } finally {
      pool.shutdownNow();
    }
    assertEquals(1, hookRuns.get(), "an agent-internal thread must not reach the hook");
    assertEquals(2, WovenTarget.hookedCalls.get(), "the method body itself still runs");

    // The mark is scoped: a later plain call on a pooled thread is intercepted again.
    final CountDownLatch after = new CountDownLatch(1);
    ExecutorService second = Executors.newSingleThreadExecutor();
    try {
      second.execute(
          new Runnable() {
            @Override
            public void run() {
              new WovenTarget().observedByAi();
              after.countDown();
            }
          });
      assertTrue(after.await(5, TimeUnit.SECONDS));
    } finally {
      second.shutdownNow();
    }
    assertEquals(2, hookRuns.get(), "the mark must not outlive its task");
    assertFalse(AiThreads.isInternalThread());
  }
}
