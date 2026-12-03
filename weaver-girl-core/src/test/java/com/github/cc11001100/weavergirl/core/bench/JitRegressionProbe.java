package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.core.WeaverGirl;
import java.lang.reflect.Method;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.implementation.FixedValue;

/**
 * The deopt profile of hot instrumentation, measured on a live JVM. Answers "we must retransform
 * after startup and on every pointcut swap — how expensive is that, and where does the cost go".
 *
 * <p>Produces three numbers, each of which drives a decision in {@code docs/jit-regression.md}:
 *
 * <ul>
 *   <li>The recovery curve after one retransform (interpreted → C1 plateau → C2).
 *   <li>One batched retransform vs one call per class, which is why the engine batches.
 *   <li>A same-pointcut hook-logic swap, which the engine now performs with zero retransforms.
 * </ul>
 *
 * <pre>
 *   java -XX:+UnlockDiagnosticVMOptions -XX:+PrintCompilation \
 *     -cp &lt;core test classpath&gt; com.github.cc11001100.weavergirl.core.bench.JitRegressionProbe
 * </pre>
 */
public final class JitRegressionProbe {

  private static final int SEGMENT = 100_000;
  /**
   * Where {@code -XX:+PrintCompilation} output was redirected. HotSpot writes it to stdout, not
   * stderr, so the probe cannot capture it in-process; the runbook runs the probe with
   * {@code > file} and passes {@code -Dwg.jitLog=file}.
   */
  private static final String JIT_LOG = System.getProperty("wg.jitLog");

  public static void main(String[] args) throws Exception {
    java.io.PrintStream out = System.err;
    java.lang.instrument.Instrumentation instrumentation = ByteBuddyAgent.install();

    Class<?> target = defineTarget("probe.recovery.Target");
    Object instance = target.getDeclaredConstructor().newInstance();
    Method work = target.getMethod("work", long.class);

    // 1) Recovery after one retransform: no instrumentation, so this isolates the JIT's own
    //    compile/deopt cycle from the cost of running advice.
    for (int i = 0; i < 40; i++) {
      segment(work, instance);
    }
    long baseline = segment(work, instance);
    out.println("baseline (unwoven): " + perCall(baseline) + " ns/call");
    instrumentation.retransformClasses(target);
    out.print("recovery after retransform: ");
    for (int i = 1; i <= 12; i++) {
      out.print(perCall(segment(work, instance)) + (i < 12 ? " " : ""));
    }
    out.println(" ns/call (each segment = " + SEGMENT + " calls)");

    // 2) Batched vs per-class retransform over the same number of classes.
    Class<?>[] types = new Class<?>[32];
    for (int i = 0; i < types.length; i++) {
      types[i] = defineTarget("probe.recovery.Batch" + i);
    }
    long singleStart = System.nanoTime();
    for (Class<?> type : types) {
      instrumentation.retransformClasses(type);
    }
    long singleNs = System.nanoTime() - singleStart;
    long batchStart = System.nanoTime();
    instrumentation.retransformClasses(types);
    long batchNs = System.nanoTime() - batchStart;
    out.println(
        "32 classes: one call each = "
            + singleNs / 1_000_000
            + " ms, one batched call = "
            + batchNs / 1_000_000
            + " ms");

    // 3) A same-pointcut hook-logic swap: re-registering the same definition name replaces the
    //    interceptor in place, so the matching set is unchanged and the engine must not retransform.
    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation);
    try {
      Class<?> swap = defineTarget("probe.recovery.SwapTarget");
      Object swapInstance = swap.getDeclaredConstructor().newInstance();
      Method swapWork = swap.getMethod("work", long.class);
      agent.intercept("probe.recovery.SwapTarget").method("work").before(inv -> {}).install();
      for (int i = 0; i < 30; i++) {
        segment(swapWork, swapInstance);
      }
      long beforeSwap = segment(swapWork, swapInstance);
      int invalidationsBefore = invalidations("probe.recovery.SwapTarget");
      agent.intercept("probe.recovery.SwapTarget").method("work").before(inv -> {}).install();
      int invalidationsAfter = invalidations("probe.recovery.SwapTarget");
      // invalidationsBefore/After come from a whole-process log; the engine's own "Retransformed N"
      // line is the authoritative statement (see docs/jit-regression.md).
      for (int i = 0; i < 30; i++) {
        segment(swapWork, swapInstance);
      }
      long afterSwap = segment(swapWork, swapInstance);
      out.println(
          "hook logic swapped: "
              + perCall(beforeSwap)
              + " -> "
              + perCall(afterSwap)
              + " ns/call, SwapTarget deopt lines (whole log): "
              + invalidationsAfter);
    } finally {
      agent.shutdown();
    }
  }

  /** Compiled methods of {@code className} thrown away, read from the captured PrintCompilation log. */
  private static int invalidations(String className) {
    if (JIT_LOG == null) {
      return -1;
    }
    int count = 0;
    try {
      for (String line : java.nio.file.Files.readAllLines(java.nio.file.Paths.get(JIT_LOG))) {
        if (line.contains("made not entrant") && line.contains(className)) {
          count++;
        }
      }
    } catch (java.io.IOException unreadable) {
      return -1;
    }
    return count;
  }

  private static Class<?> defineTarget(String name) {
    return new ByteBuddy()
        .subclass(Object.class)
        .name(name)
        .defineMethod("work", long.class, net.bytebuddy.description.modifier.Visibility.PUBLIC)
        .withParameter(long.class)
        .intercept(FixedValue.value(7L))
        .make()
        .load(JitRegressionProbe.class.getClassLoader(), ClassLoadingStrategy.Default.CHILD_FIRST)
        .getLoaded();
  }

  private static long perCall(long totalNs) {
    return totalNs / SEGMENT;
  }

  private static long segment(Method work, Object target) {
    long started = System.nanoTime();
    try {
      long sink = 0;
      for (long i = 0; i < SEGMENT; i++) {
        sink += (Long) work.invoke(target, i);
      }
      if (sink == 42L) {
        System.err.println("impossible");
      }
    } catch (Exception reflection) {
      throw new IllegalStateException(reflection);
    }
    return System.nanoTime() - started;
  }
}
