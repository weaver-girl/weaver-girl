package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.core.WeaverGirl;
import java.lang.instrument.Instrumentation;
import net.bytebuddy.agent.ByteBuddyAgent;
import probefixture.DynamicPointcutTarget;

/**
 * The baseline for {@link DynamicPointcutProbe}: the same hot target, the same agent, the same
 * measurement, but no pointcut ever installed. The difference between the two runs is the cost of
 * the one retransform that produced a new definition mid-traffic.
 *
 * <pre>
 *   java -XX:+EnableDynamicAgentLoading -cp &lt;agent+test classpath&gt; \
 *     com.github.cc11001100.weavergirl.core.bench.DynamicPointcutBaselineProbe
 * </pre>
 */
public final class DynamicPointcutBaselineProbe {

  private DynamicPointcutBaselineProbe() {}

  public static void main(String[] args) throws Exception {
    Instrumentation instrumentation = ByteBuddyAgent.install();
    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation);
    try {
      long end = System.currentTimeMillis() + 3000;
      while (System.currentTimeMillis() < end) {
        DynamicPointcutTarget.sink += DynamicPointcutTarget.business(0);
      }
      StringBuilder out = new StringBuilder("no_pointcut_us_per_100k:");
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
