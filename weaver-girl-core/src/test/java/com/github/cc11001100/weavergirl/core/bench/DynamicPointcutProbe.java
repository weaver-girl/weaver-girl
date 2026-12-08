package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.core.WeaverGirl;
import java.lang.instrument.Instrumentation;
import net.bytebuddy.agent.ByteBuddyAgent;
import probefixture.DynamicPointcutTarget;

/**
 * Measures the one deoptimization the engine cannot avoid: a pointcut defined while traffic is
 * already running matches an already-hot method, so the JVM must invalidate that method's compiled
 * code (it is the contract of {@code retransformClasses}, not an implementation choice).
 *
 * <p>Reports the {@code install()} time and the next eight segments of 100k calls, so the one-time
 * recovery window is visible next to a baseline run with no pointcut (same shape, no install).
 *
 * <p>The target lives in {@code probefixture}, not here: the engine never rewrites
 * {@code com.github.cc11001100.weavergirl.*}, so a target in this package would register the hook
 * and then never be woven — a probe that measures nothing.
 *
 * <pre>
 *   java -XX:+EnableDynamicAgentLoading -cp &lt;agent+test classpath&gt; \
 *     com.github.cc11001100.weavergirl.core.bench.DynamicPointcutProbe
 * </pre>
 *
 * The numbers this produced are in {@code docs/jit-regression.md} round 17.
 */
public final class DynamicPointcutProbe {

  private DynamicPointcutProbe() {}

  public static void main(String[] args) throws Exception {
    Instrumentation instrumentation = ByteBuddyAgent.install();
    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation);
    try {
      // Quiet startup: the target runs hot, but no definition matches it yet.
      long end = System.currentTimeMillis() + 3000;
      while (System.currentTimeMillis() < end) {
        DynamicPointcutTarget.sink += DynamicPointcutTarget.business(0);
      }

      // The new definition arrives mid-traffic. This retransform is the unavoidable cost.
      long started = System.nanoTime();
      agent
          .intercept(DynamicPointcutTarget.class.getName())
          .method("business")
          .before(inv -> {})
          .install();
      System.out.println("install_us=" + (System.nanoTime() - started) / 1000);

      StringBuilder out = new StringBuilder("recovery_us_per_100k:");
      for (int segment = 0; segment < 8; segment++) {
        long t = System.nanoTime();
        for (int i = 0; i < 100_000; i++) {
          DynamicPointcutTarget.sink += DynamicPointcutTarget.business(1);
        }
        out.append(' ').append((System.nanoTime() - t) / 1000);
      }
      System.out.println(out);
    } finally {
      agent.shutdown();
    }
  }
}
