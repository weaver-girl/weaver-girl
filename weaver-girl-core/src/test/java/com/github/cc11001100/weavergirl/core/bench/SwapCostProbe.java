package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.core.WeaverGirl;
import java.lang.management.ManagementFactory;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.agent.ByteBuddyAgent;
import probefixture.DynamicPointcutTarget;

/** Per-window ns/call around three edits, plus the deopt counts both scopes (target vs dispatch). */
public final class SwapCostProbe {
  static final AtomicInteger a = new AtomicInteger();
  static final AtomicInteger b = new AtomicInteger();

  public static void main(String[] args) throws Exception {
    net.bytebuddy.agent.ByteBuddyAgent.install();
    WeaverGirl agent = WeaverGirl.bootstrap(ByteBuddyAgent.install());
    long end = System.currentTimeMillis() + 12000;
    while (System.currentTimeMillis() < end) DynamicPointcutTarget.sink += DynamicPointcutTarget.business(0);

    System.out.println("baseline_ns=" + window(200_000));
    edit("edit1", agent, () -> agent.intercept(DynamicPointcutTarget.class.getName())
        .method("business").before(inv -> a.incrementAndGet()).install());
    edit("edit2", agent, () -> agent.intercept(DynamicPointcutTarget.class.getName())
        .method("business").before(inv -> b.incrementAndGet()).install());
    edit("edit3", agent, () -> agent.intercept(DynamicPointcutTarget.class.getName())
        .method("business").before(inv -> a.incrementAndGet()).install());
    System.out.println("steady_ns=" + window(1_000_000));
    agent.shutdown();
  }

  interface Edit { void run() throws Exception; }

  static void edit(String name, WeaverGirl agent, Edit action) throws Exception {
    System.out.println("MARK " + name + "-begin " + ManagementFactory.getRuntimeMXBean().getUptime());
    long t = System.nanoTime();
    action.run();
    long installUs = (System.nanoTime() - t) / 1000;
    System.out.println("MARK " + name + "-end " + ManagementFactory.getRuntimeMXBean().getUptime());
    int hitsBefore = a.get() + b.get();
    long first = window(200_000);
    int hits = a.get() + b.get() - hitsBefore;
    // second window: is the cost gone once the dispatch path recompiled?
    long second = window(200_000);
    System.out.println(name + " install_us=" + installUs + " hits=" + hits
        + " first200k_ns=" + first + " second200k_ns=" + second);
  }

  static long window(int calls) {
    long t = System.nanoTime();
    long sum = 0;
    for (int i = 0; i < calls; i++) sum += DynamicPointcutTarget.business(1);
    DynamicPointcutTarget.sink += sum;
    return (System.nanoTime() - t) / calls;
  }
}
