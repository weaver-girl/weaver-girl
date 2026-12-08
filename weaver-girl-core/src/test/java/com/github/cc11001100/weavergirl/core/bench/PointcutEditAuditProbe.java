package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.core.WeaverGirl;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.agent.ByteBuddyAgent;
import probefixture.DynamicPointcutTarget;

/**
 * An audit of the claim "a pointcut edit on an already-woven method does not invalidate compiled
 * code". Unlike {@link AttachAfterC2Probe}, which infers the answer from segment timings, this
 * probe counts the JVM's own {@code deoptimization} log lines around each edit and checks that
 * the new hook actually fires.
 *
 * <p>Both halves matter. "No deopt" alone would also be satisfied by a hook that silently never
 * fires; "hook fired" alone would also be satisfied by a full retransform. The pair is the claim.
 *
 * <p>Run it with the log redirected to a file the probe can read and pass that path in
 * {@code -Dwg.deoptLog}:
 *
 * <pre>
 *   java -XX:+EnableDynamicAgentLoading -cp &lt;classpath&gt; \
 *     -Xlog:deoptimization=debug:file=/tmp/deopt.log \
 *     -Dwg.deoptLog=/tmp/deopt.log \
 *     com.github.cc11001100.weavergirl.core.bench.PointcutEditAuditProbe
 * </pre>
 *
 * <p>The target lives in {@code probefixture}: the engine never rewrites the agent's own package
 * tree, so a target inside it would register a hook that is never woven.
 */
public final class PointcutEditAuditProbe {

  private static final String TARGET = "DynamicPointcutTarget";
  private static final String TARGET_METHOD = "business";
  private static final String LOG = System.getProperty("wg.deoptLog");

  private static final int WARMUP_MILLIS = Integer.getInteger("warmupMs", 8000);
  private static final int CALLS = Integer.getInteger("calls", 200_000);

  private static final AtomicInteger hookACalls = new AtomicInteger();
  private static final AtomicInteger hookBCalls = new AtomicInteger();

  private PointcutEditAuditProbe() {}

  /**
   * Milliseconds since VM start, the same clock {@code -XX:+PrintCompilation} prints in column 2.
   * Markers use this clock so a reader can attribute each compilation event to the edit window it
   * falls in without guessing at wall-clock skew.
   */
  private static long uptimeMillis() {
    return java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime();
  }

  public static void main(String[] args) throws Exception {
    if (LOG == null) {
      System.err.println("set -Dwg.deoptLog=<file> and redirect -Xlog:deoptimization to it");
      return;
    }
    Instrumentation instrumentation = ByteBuddyAgent.install();
    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation);
    int firstDeopts;
    int secondDeopts;
    int swapDeopts;
    try {
      // Warm past C2. The audit only means something if the method was compiled first.
      long end = System.currentTimeMillis() + WARMUP_MILLIS;
      while (System.currentTimeMillis() < end) {
        DynamicPointcutTarget.sink += DynamicPointcutTarget.business(0);
      }
      System.err.printf(
          "warmup: %d ms, deopts of %s before any edit = %d%n",
          WARMUP_MILLIS, TARGET, countTargetDeopts());

      // Markers let an external reader split the log by edit. Xlog writes from the VM thread and
      // the file is not guaranteed to be complete at the instant this process reads it, so the
      // authoritative count is taken after the process exits.
      System.err.println("MARK edit1-begin " + uptimeMillis());
      // 1) First pointcut on a method that was never woven. The plan grows: bytecode must change.
      int before = countTargetDeopts();
      agent.intercept(DynamicPointcutTarget.class.getName()).method(TARGET_METHOD)
          .before(inv -> hookACalls.incrementAndGet()).install();
      Thread.sleep(150);
      int afterFirst = countTargetDeopts();
      System.err.println("MARK edit1-end " + uptimeMillis());
      firstDeopts = afterFirst - before;
      long hitA = runCalls();
      System.err.printf(
          "edit1 first-pointcut   : deopts +%d, hookA calls = %d%n",
          firstDeopts, hitA);

      // 2) A second hook on the same method. Plan unchanged.
      System.err.println("MARK edit2-begin " + uptimeMillis());
      before = countTargetDeopts();
      agent.intercept(DynamicPointcutTarget.class.getName()).method(TARGET_METHOD)
          .before(inv -> hookBCalls.incrementAndGet()).install();
      Thread.sleep(150);
      int afterSecond = countTargetDeopts();
      System.err.println("MARK edit2-end " + uptimeMillis());
      secondDeopts = afterSecond - before;
      long hitB = runCalls();
      System.err.printf(
          "edit2 second-hook      : deopts +%d, hookB calls = %d%n",
          secondDeopts, hitB);

      // 3) Same definition name, replaced with a different body. Plan unchanged.
      System.err.println("MARK edit3-begin " + uptimeMillis());
      before = countTargetDeopts();
      agent.intercept(DynamicPointcutTarget.class.getName()).method(TARGET_METHOD)
          .before(inv -> hookACalls.incrementAndGet()).install();
      Thread.sleep(150);
      int afterSwap = countTargetDeopts();
      System.err.println("MARK edit3-end " + uptimeMillis());
      swapDeopts = afterSwap - before;
      long hitSwap = runCalls();
      System.err.printf(
          "edit3 logic-swap      : deopts +%d, hookA calls = %d%n",
          swapDeopts, hitSwap);

      System.err.printf(
          "VERDICT first=%d second=%d swap=%d (expected: first>0 unavoidable, second=0, swap=0)%n",
          firstDeopts, secondDeopts, swapDeopts);
    } finally {
      agent.shutdown();
    }
  }

  private static long runCalls() throws InterruptedException {
    int before = hookACalls.get() + hookBCalls.get();
    long sum = 0;
    for (int i = 0; i < CALLS; i++) {
      sum += DynamicPointcutTarget.business(1);
    }
    DynamicPointcutTarget.sink += sum;
    Thread.sleep(150); // let the log file flush before the caller counts
    return hookACalls.get() + hookBCalls.get() - before;
  }

  /**
   * Deoptimization lines naming the target method, read from the log the JVM is writing.
   *
   * <p>This count is deliberately advisory: {@code -Xlog} is written by the VM thread and the file
   * can lag the instant this method reads it, so an in-process read can under-count. The
   * authoritative attribution is made outside, after the process exits, by splitting the log on the
   * {@code MARK} lines this probe prints and counting {@code made not entrant} for the target
   * between two marks.
   */
  private static int countTargetDeopts() throws IOException {
    Path log = Paths.get(LOG);
    if (Files.notExists(log)) {
      return 0;
    }
    int count = 0;
    for (String line : Files.readAllLines(log)) {
      if (line.contains(TARGET) && line.contains(TARGET_METHOD)) {
        count++;
      }
    }
    return count;
  }
}
