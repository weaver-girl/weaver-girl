package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.api.taint.Taint;

/**
 * Measures what a request actually pays after a quiet startup, with and without the agent.
 *
 * <p>Deopt counts alone cannot answer "did the agent regress the first request": a JVM recompiles
 * some JDK methods at any workload change even with no agent attached. The question that matters is
 * whether the agent's deoptimizations show up as extra latency. This probe runs the same application
 * code in both setups and reports per-request latency percentiles over the first seconds of traffic.
 *
 * <pre>
 *   java [agent flags] -Dwg.probe.quietMs=3000 -Dwg.probe.requests=6000 \
 *     -cp &lt;test-classpath&gt; com.github...bench.FirstRequestLatencyProbe
 * </pre>
 */
public final class FirstRequestLatencyProbe {

  private static volatile long sink;

  private static final String[] S = {"abcdefghijklmnopqrstuvwxyz"};
  private static final int QUIET_MILLIS = Integer.getInteger("wg.probe.quietMs", 3000);
  private static final int REQUESTS = Integer.getInteger("wg.probe.requests", 6000);
  private static final int ITERATIONS = Integer.getInteger("wg.probe.iterations", 500);

  private FirstRequestLatencyProbe() {}

  /** One request's worth of work: substring over a request value, then an indy concat. */
  private static long request(int i) {
    String value = S[0];
    long sum = 0;
    for (int k = 0; k < ITERATIONS; k++) {
      sum += value.substring(2, 10).length();
      sum += ("id-" + i).length();
    }
    return sum;
  }

  /** Interpolated percentile of a sorted sample. */
  private static long percentile(long[] sorted, double p) {
    int index = (int) Math.round(p * (sorted.length - 1));
    return sorted[index];
  }

  public static void main(String[] args) {
    // Phase 1: a quiet startup loop with no scope, which is what an idle application does.
    long end = System.currentTimeMillis() + QUIET_MILLIS;
    while (System.currentTimeMillis() < end) {
      sink += request(0);
    }

    // Phase 2: traffic. Each element is one request, timed from its own start.
    long[] latencies = new long[REQUESTS];
    Taint.openScope();
    try {
      for (int i = 0; i < REQUESTS; i++) {
        String tagged = S[0];
        Taint.tag(tagged, Taint.PARAMETER_PREFIX + "q");
        long started = System.nanoTime();
        sink += request(i);
        latencies[i] = System.nanoTime() - started;
      }
    } finally {
      Taint.closeScope();
    }

    long[] sorted = latencies.clone();
    java.util.Arrays.sort(sorted);
    long total = 0;
    for (long l : sorted) {
      total += l;
    }
    System.out.println(
        "requests="
            + REQUESTS
            + " mean_us="
            + String.format("%.1f", total / 1000.0 / REQUESTS)
            + " p50_us="
            + percentile(sorted, 0.5) / 1000
            + " p99_us="
            + percentile(sorted, 0.99) / 1000
            + " max_us="
            + sorted[sorted.length - 1] / 1000
            + " first10_us="
            + firstTen(latencies));
  }

  private static String firstTen(long[] latencies) {
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < 10 && i < latencies.length; i++) {
      if (i > 0) {
        out.append(',');
      }
      out.append(latencies[i] / 1000);
    }
    return out.toString();
  }
}
