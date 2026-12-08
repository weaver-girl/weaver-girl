package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.api.taint.Taint;
import com.github.cc11001100.weavergirl.api.taint.TaintPropagation;

/**
 * The "first request after a quiet startup" shape, as a runnable probe.
 *
 * <p>This is the scenario the taint deopt fix targets: a JVM booted with the agent whose first
 * seconds are entirely untainted work, then the first request opens a scope. HotSpot compiles the
 * taint helpers against "no scope" during the quiet phase; the scope opening flips the answer.
 *
 * <p>Run it with the agent attached and collect the deoptimizations that land on the request:
 *
 * <pre>
 *   java -javaagent:weaver-girl-agent.jar=plugins=&lt;dir&gt;,taint=true \
 *     -Xlog:deoptimization=debug \
 *     -cp &lt;test-classpath&gt; com.github.cc11001100.weavergirl.core.bench.ScopeLateProbe
 * </pre>
 *
 * Then count the lines mentioning a {@code com.github.cc11001100...taint} type. The reference
 * result in {@code docs/jit-regression.md} (round 16) is zero.
 *
 * <p>Both phases must be long enough for C2 to compile during them: the quiet phase is what an
 * application does before traffic, and the request phase is what pays for the flip.
 */
public final class ScopeLateProbe {

  /** Keeps the loop from being dead-code eliminated. */
  private static volatile long sink;

  private static final String[] S = {"abcdefghijklmnopqrstuvwxyz"};

  private static final int QUIET_MILLIS = Integer.getInteger("quietMs", 3000);

  private static final int REQUEST_MILLIS = Integer.getInteger("requestMs", 3000);

  private ScopeLateProbe() {}

  /** One woven {@code substring} call plus a concat, the two hottest request shapes. */
  private static long work(int n) {
    String[] s = S;
    long sum = 0;
    for (int i = 0; i < n; i++) {
      sum += s[0].substring(2, 10).length();
      sum += ("id-" + i).length();
    }
    return sum;
  }

  public static void main(String[] args) {
    // Phase 1: no scope. This is the quiet startup: health checks, wiring, framework scans.
    long end = System.currentTimeMillis() + QUIET_MILLIS;
    while (System.currentTimeMillis() < end) {
      sink += work(200_000);
    }
    // Phase 2: the first request opens a scope and keeps working inside it.
    Taint.openScope();
    try {
      end = System.currentTimeMillis() + REQUEST_MILLIS;
      while (System.currentTimeMillis() < end) {
        String tagged = S[0];
        Taint.tag(tagged, Taint.PARAMETER_PREFIX + "q");
        sink += work(200_000);
        TaintPropagation.propagateSubstring(new String(S[0]), S[0], 0, 4);
      }
    } finally {
      Taint.closeScope();
    }
    System.out.println("done sink=" + (sink & 1));
  }
}
