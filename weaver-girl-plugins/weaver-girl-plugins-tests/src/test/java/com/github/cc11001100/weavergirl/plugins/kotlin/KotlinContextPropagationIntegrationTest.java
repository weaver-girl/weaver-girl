package com.github.cc11001100.weavergirl.plugins.kotlin;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.api.context.ThreadContext;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.core.transformer.WeaverTransformer;
import java.lang.instrument.Instrumentation;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlinx.coroutines.ExecutorCoroutineDispatcher;
import kotlinx.coroutines.ThreadPoolDispatcherKt;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * End-to-end test for the kotlin plugin's coroutine dispatch context propagation.
 *
 * <p>Captures a {@code ThreadContext} value on the dispatching thread, hands a plain {@code
 * Runnable} to {@code CoroutineDispatcher.dispatch(CoroutineContext, Runnable)}, and asserts the
 * runnable observes the value on the worker thread and that the worker keeps nothing afterwards.
 *
 * <p>Uses {@code newSingleThreadContext(...)} — a {@code ThreadPoolDispatcher}, i.e. a real
 * {@code CoroutineDispatcher} on a real thread — so the path is the one a coroutine actually
 * takes: {@code ExecutorCoroutineDispatcherBase.dispatch} → {@code Executor.execute}.
 *
 * <p>The class supports a sabotage run: with {@code -Dweavergirl.reactive.sabotage=true} it
 * registers the plugin with {@code propagateContext=false}, which must make the assertions fail.
 */
class KotlinContextPropagationIntegrationTest {

  private static final String TRACE = "traceId";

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
    Assumptions.assumeTrue(
        instrumentation.isRetransformClassesSupported(),
        "JVM does not support class retransformation");

    registry = new DefaultInterceptorRegistry();
    InterceptorHolder.setRegistry(registry);
    ThreadContext.clear();
  }

  @AfterEach
  void tearDown() {
    ThreadContext.clear();
    InterceptorHolder.setRegistry(null);
  }

  @Test
  void dispatchCarriesTheCapturedTraceIntoTheWorker() throws Exception {
    installPlugin();

    ExecutorCoroutineDispatcher dispatcher = ThreadPoolDispatcherKt.newSingleThreadContext("kotlin-probe");
    try {
      ThreadContext.put(TRACE, "trace-coroutine-dispatch");

      AtomicReference<String> seen = new AtomicReference<>();
      AtomicReference<String> workerThread = new AtomicReference<>();
      CountDownLatch ran = new CountDownLatch(1);

      dispatcher.dispatch(
          EmptyCoroutineContext.INSTANCE,
          () -> {
            seen.set(ThreadContext.get(TRACE));
            workerThread.set(Thread.currentThread().getName());
            ran.countDown();
          });
      // Clear right after dispatch: only the wrapper can carry the value now.
      ThreadContext.clear();

      assertTrue(ran.await(10, TimeUnit.SECONDS), "the dispatched task should run");
      assertEquals(
          "trace-coroutine-dispatch",
          seen.get(),
          "the Runnable must see the trace captured when dispatch was called");
      assertNotEquals(
          Thread.currentThread().getName(),
          workerThread.get(),
          "the task must run on the dispatcher's thread, not the dispatching thread");
    } finally {
      dispatcher.close();
      ThreadContext.clear();
    }
  }

  /** Criterion #2 for coroutines: the worker does not keep a task's context after it returns. */
  @Test
  void workerKeepsNothingAfterTheTaskReturns() throws Exception {
    installPlugin();

    ExecutorCoroutineDispatcher dispatcher = ThreadPoolDispatcherKt.newSingleThreadContext("kotlin-leak-probe");
    try {
      ThreadContext.put(TRACE, "trace-first-task");
      CountDownLatch first = new CountDownLatch(1);
      dispatcher.dispatch(EmptyCoroutineContext.INSTANCE, () -> first.countDown());
      // Clear on the dispatching thread: only the wrapper can carry the value to the worker.
      ThreadContext.clear();
      assertTrue(first.await(10, TimeUnit.SECONDS), "the first task should run");

      AtomicReference<String> leaked = new AtomicReference<>("sentinel");
      CountDownLatch probed = new CountDownLatch(1);
      // Dispatch with no context on the dispatching thread: the worker must see none either.
      ThreadContext.clear();
      dispatcher.dispatch(
          EmptyCoroutineContext.INSTANCE,
          () -> {
            leaked.set(ThreadContext.get(TRACE));
            probed.countDown();
          });
      assertTrue(probed.await(10, TimeUnit.SECONDS), "the probe task should run");

      assertNull(
          leaked.get(),
          "the worker thread must hold no context after a task — ContextRunnable restores it");
    } finally {
      dispatcher.close();
      ThreadContext.clear();
    }
  }

  /** A CoroutineContext argument is not required to be EmptyCoroutineContext; pass it through. */
  @Test
  void aNonEmptyDispatchContextDoesNotChangeTheOutcome() throws Exception {
    installPlugin();

    ExecutorCoroutineDispatcher dispatcher = ThreadPoolDispatcherKt.newSingleThreadContext("kotlin-ctx-probe");
    try {
      CoroutineContext context =
          EmptyCoroutineContext.INSTANCE.plus(new kotlinx.coroutines.CoroutineName("probe"));
      ThreadContext.put(TRACE, "trace-with-name");

      AtomicReference<String> seen = new AtomicReference<>();
      CountDownLatch ran = new CountDownLatch(1);
      dispatcher.dispatch(
          context,
          () -> {
            seen.set(ThreadContext.get(TRACE));
            ran.countDown();
          });
      ThreadContext.clear();

      assertTrue(ran.await(10, TimeUnit.SECONDS), "the dispatched task should run");
      assertEquals("trace-with-name", seen.get(), "the CoroutineContext must not block propagation");
    } finally {
      dispatcher.close();
      ThreadContext.clear();
    }
  }

  private static boolean sabotage() {
    return Boolean.getBoolean("weavergirl.reactive.sabotage");
  }

  private void installPlugin() {
    Map<String, String> config = new HashMap<>();
    if (sabotage()) {
      config.put("propagateContext", "false");
    }
    KotlinPlugin plugin = new KotlinPlugin();
    plugin.init(new StubContext(config));
    plugin.registerInterceptors(registry);

    WeaverTransformer transformer = new WeaverTransformer(registry);
    transformer.setIgnoreAgentClasses(false);
    transformer.install(instrumentation);
    // The dispatcher class is loaded by the test's own references to ThreadPoolDispatcherKt,
    // which happen before install(); retransform so the advice reaches it.
    transformer.retransformLoadedClasses();
  }

  private static final class StubContext implements PluginContext {
    private final Map<String, String> config;

    StubContext(Map<String, String> config) {
      this.config = config;
    }

    @Override
    public InterceptorRegistry getRegistry() {
      return null;
    }

    @Override
    public String getConfig(String key) {
      return config.get(key);
    }

    @Override
    public String getConfig(String key, String defaultValue) {
      return config.getOrDefault(key, defaultValue);
    }

    @Override
    public Map<String, String> getAllConfig() {
      return config;
    }

    @Override
    public String getPluginName() {
      return "kotlin";
    }
  }
}
