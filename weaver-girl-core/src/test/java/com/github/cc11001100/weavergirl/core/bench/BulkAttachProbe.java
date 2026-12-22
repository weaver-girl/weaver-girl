package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.core.WeaverGirl;
import java.lang.management.ManagementFactory;
import net.bytebuddy.agent.ByteBuddyAgent;

/**
 * A pointcut pattern matching 20 already-hot classes at once: how many retransform calls does the
 * engine issue? Each call invalidates the whole class, so the count is the cost model.
 *
 * <p><strong>Use {@code interceptClassPattern}, not {@code intercept}.</strong> {@code intercept}
 * takes an exact class name and treats every character literally: {@code "pkg.Bulk*"} matches
 * nothing (a {@code *} in a regex applies only to the preceding character), so a definition built
 * that way registers, logs "Registered interceptor", and fires on zero classes — a silent no-op
 * that is easy to read as "the engine failed to weave".
 */
public final class BulkAttachProbe {
  static final java.util.concurrent.atomic.AtomicInteger HITS = new java.util.concurrent.atomic.AtomicInteger();
  public static void main(String[] args) throws Exception {
    net.bytebuddy.agent.ByteBuddyAgent.install();
    WeaverGirl agent = WeaverGirl.bootstrap(ByteBuddyAgent.install());
    // Load and heat all 20 first (no definition matches them yet).
    long end = System.currentTimeMillis() + 3000;
    while (System.currentTimeMillis() < end) {
      for (int i = 0; i < 20; i++) work(i, 0);
    }
    System.out.println("MARK bulk-begin " + ManagementFactory.getRuntimeMXBean().getUptime());
    long t = System.nanoTime();
    agent.interceptClassPattern("probefixture.bulk.Bulk.*").method("work").before(inv -> HITS.incrementAndGet()).install();
    long us = (System.nanoTime() - t) / 1000;
    System.out.println("MARK bulk-end " + ManagementFactory.getRuntimeMXBean().getUptime());
    System.out.println("bulk_install_us=" + us);
    long hitsBefore = HITS.get();
    for (int i = 0; i < 20; i++) work(i, 1);
    System.out.println("hook hits after 20 calls = " + (HITS.get() - hitsBefore));
    agent.shutdown();
  }

  /** Dispatch to each class by index, so the JIT cannot fold the loop away. */
  private static long work(int i, int n) throws Exception {
    Class<?> c = Class.forName("probefixture.bulk.Bulk" + i);
    long v = (Long) c.getMethod("work", int.class).invoke(null, n);
    c.getField("sink").setLong(null, v);
    return v;
  }
}
