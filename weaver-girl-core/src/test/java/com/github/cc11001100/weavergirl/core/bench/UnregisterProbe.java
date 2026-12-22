package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.core.WeaverGirl;
import java.lang.management.ManagementFactory;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.agent.ByteBuddyAgent;
import probefixture.DynamicPointcutTarget;

/**
 * Does removing the last hook return the class to its un-woven bytecode, or does the woven
 * entry/exit protocol stay (and keep costing) forever? Measures ns/call at each step, so the
 * "permanently slower" answer is visible as a number, not inferred.
 */
public final class UnregisterProbe {
  static final AtomicInteger hits = new AtomicInteger();

  public static void main(String[] args) throws Exception {
    net.bytebuddy.agent.ByteBuddyAgent.install();
    WeaverGirl agent = WeaverGirl.bootstrap(ByteBuddyAgent.install());
    String cls = DynamicPointcutTarget.class.getName();
    long end = System.currentTimeMillis() + 5000;
    while (System.currentTimeMillis() < end) DynamicPointcutTarget.sink += DynamicPointcutTarget.business(0);

    // Baseline: never woven.
    System.out.println("baseline " + measure());
    System.out.println("MARK install " + ManagementFactory.getRuntimeMXBean().getUptime());
    agent.intercept(cls).method("business").before(inv -> hits.incrementAndGet()).install();
    System.out.println("hooked   " + measure());
    System.out.println("MARK unregister " + ManagementFactory.getRuntimeMXBean().getUptime());
    boolean gone = agent.getRegistry().unregister("programmatic-" + cls + "-business");
    System.out.println("unregister returned " + gone + "; registry defs = " + agent.getRegistry().getAllDefinitions().size());
    System.out.println("unhooked " + measure());
    System.out.println("hits after unregister = " + hits.get());
    agent.shutdown();
  }

  private static String measure() {
    int before = hits.get();
    long t = System.nanoTime();
    long sum = 0;
    for (int i = 0; i < 5_000_000; i++) sum += DynamicPointcutTarget.business(1);
    DynamicPointcutTarget.sink += sum;
    long ns = (System.nanoTime() - t) / 5_000_000;
    return "ns/call=" + ns + " hits=" + (hits.get() - before);
  }
}
