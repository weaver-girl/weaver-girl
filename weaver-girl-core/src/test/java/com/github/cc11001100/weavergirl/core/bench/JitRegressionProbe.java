package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.core.WeaverGirl;
import java.lang.management.ManagementFactory;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.implementation.FixedValue;

/**
 * Measures the JIT regression the engine's own refresh path causes on an already hot method.
 *
 * <p>A retransform whose resulting bytes are identical to the last result is a no-op in the JVM
 * (no redefinition, nothing invalidated). The engine's refresh is
 * {@code reset -> install -> retransform}: the reset pushes the original bytecode back, the new
 * chain weaves the advice in again, so the class <em>does</em> change and the JVM throws away its
 * compiled methods. That is what a timed refresh, a config reload or a plugin rescan does.
 *
 * <p>The target is a class defined by this probe under {@code probe.target.*} — not under the
 * agent's own package, which the screening policy excludes — and hosted by its own loader, so
 * retransformation reaches it the way it reaches an application class.
 *
 * <pre>
 *   java -XX:+UnlockDiagnosticVMOptions -XX:+PrintCompilation \
 *     -cp &lt;core test classpath&gt; com.github.cc11001100.weavergirl.core.bench.JitRegressionProbe
 * </pre>
 */
public final class JitRegressionProbe {

  private static final long ITERATIONS = 5_000_000L;
  private static final java.io.ByteArrayOutputStream JIT_LOG = new java.io.ByteArrayOutputStream();
  private static final java.io.PrintStream ORIGINAL_ERR = System.err;

  public static void main(String[] args) throws Exception {
    System.setErr(new java.io.PrintStream(JIT_LOG, true));

    String targetName = "probe.target.HotTarget";
    Class<?> target = defineTarget(targetName);

    java.lang.instrument.Instrumentation instrumentation = ByteBuddyAgent.install();
    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation);
    agent
        .intercept(targetName)
        .method("work")
        .before(invocation -> {})
        .install();
    System.out.println(
        "woven contains=" + agent.getTransformedClasses().contains(targetName));

    Object instance = target.getDeclaredConstructor().newInstance();
    java.lang.reflect.Method work = target.getMethod("work", long.class);

    runLoop(work, instance, targetName);
    long baseline = runLoop(work, instance, targetName);
    System.out.println("Baseline loop: " + baseline + " ns (" + perCall(baseline) + " ns/call)");

    // Settle the JIT first: a warm loop on its own can still leave a recompile in flight, and
    // counting that as "the refresh did it" would overstate. Two more warm loops and only then a
    // refresh.
    runLoop(work, instance, targetName);
    runLoop(work, instance, targetName);
    int before = invalidations(targetName);
    long started = System.nanoTime();
    int retransformed = agent.reloadAndRetransform();
    long refreshNs = System.nanoTime() - started;
    long warmLoop = runLoop(work, instance, targetName);
    long afterRefresh = runLoop(work, instance, targetName);
    System.out.println(
        "Refresh retransformed "
            + retransformed
            + " classes; invalidations: "
            + (invalidations(targetName) - before));
    System.out.println(
        "First loop after refresh (cold): "
            + warmLoop
            + " ns ("
            + perCall(warmLoop)
            + " ns/call)");
    System.out.println(
        "Second loop after refresh (recompiled): "
            + afterRefresh
            + " ns ("
            + perCall(afterRefresh)
            + " ns/call), refresh took "
            + refreshNs / 1_000_000
            + " ms");

    int repeatedBefore = invalidations(targetName);
    long repeatedStart = System.nanoTime();
    for (int round = 0; round < 5; round++) {
      agent.reloadAndRetransform();
      runLoop(work, instance, targetName);
    }
    long repeatedNs = System.nanoTime() - repeatedStart;
    System.out.println(
        "Invalidations across 5 refreshes: " + (invalidations(targetName) - repeatedBefore));
    System.out.println(
        "5 rounds, refreshed before each: "
            + repeatedNs
            + " ns ("
            + perCall(repeatedNs / 5)
            + " ns/call per round)");

    // 5) A definition added for a different class: the hot target must NOT be retransformed.
    int addedBefore = invalidations(targetName);
    agent.intercept("probe.target.Other").method("work").before(invocation -> {}).install();
    System.out.println(
        "Invalidations of the hot target after adding a definition for another class: "
            + (invalidations(targetName) - addedBefore));

    long recoveredWarm = runLoop(work, instance, targetName);
    long recovered = runLoop(work, instance, targetName);
    System.out.println(
        "Recovered loop after re-warming: " + recovered + " ns (" + perCall(recovered) + " ns/call)");

    System.setErr(ORIGINAL_ERR);
    System.out.println(
        "Total compile time: " + ManagementFactory.getCompilationMXBean().getTotalCompilationTime() + " ms");
    agent.shutdown();
  }

  /** A small class defined by this probe, outside the agent's package screening. */
  private static Class<?> defineTarget(String name) {
    return new ByteBuddy()
        .subclass(Object.class)
        .name(name)
        .defineMethod("work", long.class, net.bytebuddy.description.modifier.Visibility.PUBLIC)
        .withParameter(long.class)
        .intercept(FixedValue.value(1L))
        .make()
        .load(JitRegressionProbe.class.getClassLoader(), ClassLoadingStrategy.Default.CHILD_FIRST)
        .getLoaded();
  }

  private static long perCall(long totalNs) {
    return totalNs / ITERATIONS;
  }

  private static long runLoop(java.lang.reflect.Method work, Object target, String targetName) {
    long started = System.nanoTime();
    long sink = 0;
    try {
      for (long i = 0; i < ITERATIONS; i++) {
        sink += (Long) work.invoke(target, i);
      }
    } catch (Exception reflection) {
      throw new IllegalStateException(reflection);
    }
    long elapsed = System.nanoTime() - started;
    if (sink == 42L) {
      System.out.println("impossible");
    }
    return elapsed;
  }

  /** Compiled methods of the target the JVM threw away, from the PrintCompilation stream. */
  private static int invalidations(String targetName) {
    int count = 0;
    for (String line : JIT_LOG.toString().split("\\r?\\n")) {
      if (line.contains("made not entrant") && line.contains(targetName)) {
        count++;
      }
    }
    return count;
  }
}
