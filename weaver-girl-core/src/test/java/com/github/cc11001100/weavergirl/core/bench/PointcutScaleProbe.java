package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import com.github.cc11001100.weavergirl.core.WeaverGirl;
import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import java.lang.reflect.Method;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.implementation.FixedValue;

/**
 * How the engine scales when a product registers a very large number of pointcuts.
 *
 * <p>Three costs can each scale with registry size, and each is broken out so a regression shows
 * which one moved:
 *
 * <ul>
 *   <li><b>register</b> — bulk registration (used to be O(N^2): register replaced by name with a
 *       full-list scan).
 *   <li><b>lookup</b> — resolving one class's interceptors in steady state (used to scan every
 *       definition, including exact-name ones, on every lookup).
 *   <li><b>hot call</b> — per invocation of an already-woven method. This one is served from a
 *       per-generation cache and must stay flat.
 * </ul>
 *
 * <p>Run with {@code -Dn=10000} to pick the pointcut count (defaults to 10000):
 *
 * <pre>
 *   java -Dn=10000 -cp &lt;core test classpath&gt; com.github.cc11001100.weavergirl.core.bench.PointcutScaleProbe
 * </pre>
 */
public final class PointcutScaleProbe {

  private static final int WARM_LOOKUPS = 100;
  private static final int LOOKUP_TRIALS = 20_000;
  private static final long HOT_CALLS = 500_000L;

  public static void main(String[] args) throws Exception {
    int n = Integer.getInteger("n", 10000);
    java.lang.instrument.Instrumentation instrumentation = ByteBuddyAgent.install();
    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation);
    try {
      // One real hook on the target, then N unrelated exact-name pointcuts.
      agent.intercept("scale.ProbeTarget").method("work").before(inv -> {}).install();
      long registerStart = System.nanoTime();
      for (int i = 0; i < n; i++) {
        agent
            .getRegistry()
            .register(
                new InterceptorDefinition(
                    "bulk-" + i,
                    new Pointcut(
                        ClassMatcher.byName("scale.Unrelated" + i),
                        MethodMatcher.byName("handle")),
                    new Interceptor() {},
                    0));
      }
      long registerMs = (System.nanoTime() - registerStart) / 1_000_000;

      Class<?> target = defineTarget("scale.ProbeTarget");
      Object instance = target.getDeclaredConstructor().newInstance();
      Method work = target.getMethod("work", long.class);

      // Steady-state lookup, warmed past the one-off index rebuild.
      for (int i = 0; i < WARM_LOOKUPS; i++) {
        agent.getRegistry().getInterceptorsForClass("scale.ProbeTarget");
      }
      long lookupStart = System.nanoTime();
      for (int i = 0; i < LOOKUP_TRIALS; i++) {
        agent.getRegistry().getInterceptorsForClass("scale.ProbeTarget");
      }
      long lookupNs = (System.nanoTime() - lookupStart) / LOOKUP_TRIALS;

      // The hot path the inlined advice actually runs.
      for (int i = 0; i < 30; i++) {
        work.invoke(instance, (long) i);
      }
      long callStart = System.nanoTime();
      long sink = 0;
      for (long i = 0; i < HOT_CALLS; i++) {
        sink += (Long) work.invoke(instance, i);
      }
      long hotNs = (System.nanoTime() - callStart) / HOT_CALLS;

      // The cached dispatch lookup on its own.
      for (int i = 0; i < 1000; i++) {
        InterceptorHolder.dispatch("scale.ProbeTarget", "work");
      }
      long dispatchStart = System.nanoTime();
      for (int i = 0; i < 200_000; i++) {
        InterceptorHolder.dispatch("scale.ProbeTarget", "work");
      }
      long dispatchNs = (System.nanoTime() - dispatchStart) / 200_000;

      System.out.println("pointcuts=" + n);
      System.out.println("register-ms=" + registerMs);
      System.out.println("lookup-ns=" + lookupNs);
      System.out.println("hot-call-ns=" + hotNs);
      System.out.println("dispatch-ns=" + dispatchNs);
      if (sink == 42L) {
        System.out.println("impossible");
      }
    } finally {
      agent.shutdown();
    }
  }

  private static Class<?> defineTarget(String name) {
    return new ByteBuddy()
        .subclass(Object.class)
        .name(name)
        .defineMethod("work", long.class, net.bytebuddy.description.modifier.Visibility.PUBLIC)
        .withParameter(long.class)
        .intercept(FixedValue.value(7L))
        .make()
        .load(
            PointcutScaleProbe.class.getClassLoader(), ClassLoadingStrategy.Default.CHILD_FIRST)
        .getLoaded();
  }
}
