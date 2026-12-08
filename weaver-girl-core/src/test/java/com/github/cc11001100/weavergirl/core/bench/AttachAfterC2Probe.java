package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.core.WeaverGirl;
import java.lang.instrument.Instrumentation;
import net.bytebuddy.agent.ByteBuddyAgent;
import probefixture.DynamicPointcutTarget;

/**
 * The attach-mode case: a JVM that has run long enough for the target to reach C2, then a
 * definition arrives at runtime. Answers the question the engine's "planWouldGrow" rule is for:
 *
 * <p>which runtime pointcut edits invalidate compiled code, and which do not have to?
 *
 * <p>Three edits are measured on the same hot method, each timed separately so a first install
 * cannot be blamed on the second:
 *
 * <ul>
 *   <li><b>first</b> — the method is not woven yet. The plan grows, so bytecode must change and the
 *       JVM invalidates the method. This one is unavoidable.
 *   <li><b>second-hook</b> — another interceptor on the method just woven. The plan (method + mode +
 *       hook names) is unchanged, so no bytecode is needed and nothing should be invalidated.
 *   <li><b>logic-swap</b> — the same definition name with a different implementation body. Also
 *       unchanged bytecode, because the woven code dispatches through the registry at call time.
 * </ul>
 *
 * <p>Each edit is followed by one 100k-call segment; the first segment after the edit is where a
 * code invalidation would show ({@code after_first}, {@code after_second}, {@code after_swap}).
 *
 * <pre>
 *   java -XX:+EnableDynamicAgentLoading -cp &lt;agent+test classpath&gt; \
 *     com.github.cc11001100.weavergirl.core.bench.AttachAfterC2Probe
 * </pre>
 *
 * <p>The target lives in {@code probefixture}: the engine never rewrites the agent's own package tree.
 */
public final class AttachAfterC2Probe {

  private static final int WARMUP_MILLIS = Integer.getInteger("warmupMs", 8000);

  private AttachAfterC2Probe() {}

  public static void main(String[] args) throws Exception {
    Instrumentation instrumentation = ByteBuddyAgent.install();
    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation);
    try {
      // Long warm-up: the point is C2, not C1. The segment right before the first edit is the
      // baseline the later segments are compared against.
      long end = System.currentTimeMillis() + WARMUP_MILLIS;
      while (System.currentTimeMillis() < end) {
        DynamicPointcutTarget.sink += DynamicPointcutTarget.business(0);
      }

      String name = DynamicPointcutTarget.class.getName();

      long started = System.nanoTime();
      agent.intercept(name).method("business").before(inv -> {}).install();
      long firstUs = (System.nanoTime() - started) / 1000;
      long baseline = segment();
      long afterFirst = segment();

      started = System.nanoTime();
      // A second interceptor on the same method: the plan is the same, so the JVM should not see
      // new bytes. The hook must still fire without a retransform.
      agent.intercept(name).method("business").before(inv -> {}).install();
      long secondUs = (System.nanoTime() - started) / 1000;
      long afterSecond = segment();

      started = System.nanoTime();
      // Same definition name, replaced in place with a different lambda body.
      agent.intercept(name).method("business").before(inv -> System.nanoTime()).install();
      long swapUs = (System.nanoTime() - started) / 1000;
      long afterSwap = segment();

      System.out.println(
          "baseline_us_per_100k=" + baseline
              + " first_install_us=" + firstUs
              + " second_install_us=" + secondUs
              + " swap_install_us=" + swapUs);
      System.out.println(
          "after_first_us_per_100k=" + afterFirst
              + " after_second_us_per_100k=" + afterSecond
              + " after_swap_us_per_100k=" + afterSwap);
    } finally {
      agent.shutdown();
    }
  }

  private static long segment() {
    long t = System.nanoTime();
    for (int i = 0; i < 100_000; i++) {
      DynamicPointcutTarget.sink += DynamicPointcutTarget.business(1);
    }
    return (System.nanoTime() - t) / 1000;
  }
}
