package com.github.cc11001100.weavergirl.plugins.reactor;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.api.context.ThreadContext;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.core.transformer.WeaverTransformer;
import java.lang.instrument.Instrumentation;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import reactor.core.CoreSubscriber;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * End-to-end test for the reactor plugin's context propagation.
 *
 * <p>Installs a real transformer, subscribes on a thread that carries {@link
 * ThreadContext} values, and asserts they are visible where Reactor actually runs the pipeline — a
 * scheduler thread that never saw them — and that the scheduler thread keeps nothing afterwards.
 *
 * <p>Every case subscribes from the test thread and clears it immediately after, so a value visible
 * on the worker can only have arrived through the wrapper the plugin wove into {@code
 * subscribe(Subscriber)} / {@code subscribe(CoreSubscriber)}.
 *
 * <p>The class supports a sabotage run: with {@code -Dweavergirl.reactive.sabotage=true} it
 * registers the plugin with {@code propagateContext=false}, which must make the assertions fail.
 * The verify gate uses that direction to prove the test can actually fail.
 */
class ReactorContextPropagationIntegrationTest {

  private static final String TENANT = "tenantId";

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

  /**
   * The criterion's shape: the subscription is created on a thread with a tenant, the value is
   * delivered after a publishOn hop on a scheduler thread, and the terminal consumer — the
   * downstream subscriber Reactor calls last — still sees the tenant.
   */
  @Test
  void publishOnDeliversTheCapturedTenantToTheTerminalConsumer() throws Exception {
    installPlugin();

    Scheduler scheduler = Schedulers.newSingle("reactor-probe-worker");
    try {
      ThreadContext.put(TENANT, "tenant-reactor");

      AtomicReference<String> seen = new AtomicReference<>();
      AtomicReference<String> workerThread = new AtomicReference<>();
      CountDownLatch delivered = new CountDownLatch(1);

      Flux.interval(Duration.ofMillis(20), scheduler)
          .take(1)
          .publishOn(scheduler)
          .subscribe(
              value -> {
                seen.set(ThreadContext.get(TENANT));
                workerThread.set(Thread.currentThread().getName());
                delivered.countDown();
              });

      // Clear before the value arrives: only the wrapper can still carry the tenant.
      ThreadContext.clear();

      assertTrue(delivered.await(10, TimeUnit.SECONDS), "the interval publisher should emit");
      assertEquals(
          "tenant-reactor",
          seen.get(),
          "the terminal consumer must see the tenant captured at subscribe time");
      assertNotEquals(
          Thread.currentThread().getName(),
          workerThread.get(),
          "the consumer must have run on the scheduler thread, not the subscribing thread");
    } finally {
      scheduler.dispose();
      ThreadContext.clear();
    }
  }

  /** A custom {@link CoreSubscriber} rather than a lambda proves the CoreSubscriber seam itself. */
  @Test
  void customCoreSubscriberSeesTheCapturedTenant() throws Exception {
    installPlugin();

    Scheduler scheduler = Schedulers.newSingle("reactor-core-probe");
    try {
      ThreadContext.put(TENANT, "tenant-core-subscriber");

      RecordingSubscriber recorder = new RecordingSubscriber();
      Mono.just("value").publishOn(scheduler).subscribe(recorder);
      ThreadContext.clear();

      assertTrue(recorder.done.await(10, TimeUnit.SECONDS), "the mono should deliver");
      assertEquals(
          "tenant-core-subscriber",
          recorder.observedTenant,
          "a CoreSubscriber registered through subscribe(Subscriber) must see the tenant");
    } finally {
      scheduler.dispose();
      ThreadContext.clear();
    }
  }

  /**
   * Criterion #2: once the callbacks are over the scheduler thread holds no subscription state, so
   * a later task on the same worker cannot inherit a tenant.
   */
  @Test
  void workerThreadKeepsNothingAfterTheSubscriptionCompletes() throws Exception {
    installPlugin();

    Scheduler scheduler = Schedulers.newSingle("reactor-leak-probe");
    Scheduler.Worker probe = scheduler.createWorker();
    try {
      ThreadContext.put(TENANT, "tenant-leak");

      CountDownLatch done = new CountDownLatch(1);
      Flux.interval(Duration.ofMillis(20), scheduler).take(1).publishOn(scheduler)
          .subscribe(value -> done.countDown());
      ThreadContext.clear();
      assertTrue(done.await(10, TimeUnit.SECONDS), "the interval publisher should emit");

      AtomicReference<String> leaked = new AtomicReference<>("sentinel");
      CountDownLatch probed = new CountDownLatch(1);
      probe.schedule(
          () -> {
            leaked.set(ThreadContext.get(TENANT));
            probed.countDown();
          });
      assertTrue(probed.await(10, TimeUnit.SECONDS), "the probe task should run on the worker");

      assertNull(
          leaked.get(),
          "the worker thread must hold no tenant after the subscription — the wrapper restores the"
              + " thread's prior context when each callback returns");
    } finally {
      probe.dispose();
      scheduler.dispose();
      ThreadContext.clear();
    }
  }

  /** Disposing a live subscription leaves no residue on the thread that was running it. */
  @Test
  void disposingAPeriodicSubscriptionLeavesNoTenantOnTheWorker() throws Exception {
    installPlugin();

    Scheduler scheduler = Schedulers.newSingle("reactor-dispose-probe");
    Scheduler.Worker probe = scheduler.createWorker();
    Disposable subscription = null;
    try {
      ThreadContext.put(TENANT, "tenant-dispose");
      CountDownLatch first = new CountDownLatch(1);
      subscription =
          Flux.interval(Duration.ofMillis(20), scheduler)
              .publishOn(scheduler)
              .subscribe(value -> first.countDown());
      ThreadContext.clear();
      assertTrue(first.await(10, TimeUnit.SECONDS), "the periodic publisher should emit");
      subscription.dispose();
      subscription = null;

      // Let the cancellation settle, then read the worker thread directly.
      TimeUnit.MILLISECONDS.sleep(100);
      AtomicReference<String> leaked = new AtomicReference<>("sentinel");
      CountDownLatch probed = new CountDownLatch(1);
      probe.schedule(
          () -> {
            leaked.set(ThreadContext.get(TENANT));
            probed.countDown();
          });
      assertTrue(probed.await(10, TimeUnit.SECONDS), "the probe task should run on the worker");
      assertNull(leaked.get(), "a disposed subscription must leave no tenant on the worker");
    } finally {
      if (subscription != null) {
        subscription.dispose();
      }
      probe.dispose();
      scheduler.dispose();
      ThreadContext.clear();
    }
  }

  /**
   * Whether the verify gate asked for the sabotage run: the plugin then registers its hooks with
   * {@code propagateContext=false}, and every assertion above must fail.
   */
  private static boolean sabotage() {
    return Boolean.getBoolean("weavergirl.reactive.sabotage");
  }

  private void installPlugin() {
    Map<String, String> config = new HashMap<>();
    if (sabotage()) {
      config.put("propagateContext", "false");
    }
    ReactorPlugin plugin = new ReactorPlugin();
    plugin.init(new StubContext(config));
    plugin.registerInterceptors(registry);

    WeaverTransformer transformer = new WeaverTransformer(registry);
    transformer.setIgnoreAgentClasses(false);
    transformer.install(instrumentation);
    // Reactor classes are already loaded by the time this test runs (the subscriptions above
    // reference them), so retransform so the advice reaches them.
    transformer.retransformLoadedClasses();
  }

  /** Records what the Reactor-delivered callback saw. */
  private static final class RecordingSubscriber implements CoreSubscriber<String> {
    private final CountDownLatch done = new CountDownLatch(1);
    private volatile String observedTenant;

    @Override
    public void onSubscribe(Subscription s) {
      s.request(Long.MAX_VALUE);
    }

    @Override
    public void onNext(String s) {
      observedTenant = ThreadContext.get(TENANT);
      done.countDown();
    }

    @Override
    public void onError(Throwable t) {
      done.countDown();
    }

    @Override
    public void onComplete() {
      done.countDown();
    }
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
      return "reactor";
    }
  }
}
