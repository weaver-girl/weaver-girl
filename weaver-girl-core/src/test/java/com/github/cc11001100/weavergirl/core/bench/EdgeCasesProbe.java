package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.core.WeaverGirl;
import java.lang.management.ManagementFactory;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.agent.ByteBuddyAgent;
import probefixture.DynamicPointcutTarget;

/**
 * The edges the "plan fingerprint" rule has to answer, measured on one already-hot class:
 *
 * <ol>
 *   <li>register two hooks on the same method, then unregister one — does the plan shrink force a
 *       retransform (the surviving hook can still be served by the woven dispatch)?
 *   <li>unregister the last hook — does the class get its un-woven bytecode back, or stay woven?
 *   <li>a hook on a second method of the same class — the one growth the JVM must pay for.
 * </ol>
 *
 * <p>Each step prints a MARK so an external reader can split {@code -XX:+PrintCompilation} on it.
 */
public final class EdgeCasesProbe {
  static final AtomicInteger h1 = new AtomicInteger();
  static final AtomicInteger h2 = new AtomicInteger();

  public static void main(String[] args) throws Exception {
    net.bytebuddy.agent.ByteBuddyAgent.install();
    WeaverGirl agent = WeaverGirl.bootstrap(ByteBuddyAgent.install());
    String cls = DynamicPointcutTarget.class.getName();
    long end = System.currentTimeMillis() + 6000;
    while (System.currentTimeMillis() < end) DynamicPointcutTarget.sink += DynamicPointcutTarget.business(0);

    // 1) two hooks on ONE method (the second is free, plan unchanged), then drop one.
    mark("edit0-two-hooks");
    com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry reg = agent.getRegistry();
    reg.register(new com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition(
        "edge-first-of-two",
        new com.github.cc11001100.weavergirl.api.pointcut.Pointcut(
            com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.byName(cls),
            com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.byName("business")),
        new com.github.cc11001100.weavergirl.api.interceptor.Interceptor() {
          @Override
          public void before(com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation inv) {
            h1.incrementAndGet();
          }
        }, 0));
    reg.register(new com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition(
        "edge-second-of-two",
        new com.github.cc11001100.weavergirl.api.pointcut.Pointcut(
            com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.byName(cls),
            com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.byName("business")),
        new com.github.cc11001100.weavergirl.api.interceptor.Interceptor() {
          @Override
          public void before(com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation inv) {
            h2.incrementAndGet();
          }
        }, 0));
    agent.reloadAndRetransform();
    System.out.println("after-two-hooks hits=" + window(100_000, h1, h2));

    // Register under distinct names so one of the two can be removed on its own. The builder names
    // a definition after its pointcut, so two builder hooks on one method replace each other; a
    // plain definition with an explicit name is the only way to hold both at once.
    mark("edit1-drop-one");
    boolean gone = agent.getRegistry().unregister("edge-second-of-two");
    System.out.println("dropped one of two: " + gone);
    System.out.println("after-drop-one hits=" + window(100_000, h1, h2));

    // 2) remove every definition: the class should return to its original bytecode.
    mark("edit2-drop-all");
    agent.getRegistry().unregister("edge-first-of-two");
    System.out.println("dropped all: " + agent.getRegistry().getAllDefinitions().size());
    System.out.println("after-drop-all: hooks still firing? h1=" + h1.get() + " h2=" + h2.get());
    System.out.println("business still callable: " + window(100_000, h1, h2));

    // 3) a definition on the OTHER method of the same class: the one growth that must retransform.
    mark("edit3-growth");
    long t = System.nanoTime();
    agent.intercept(cls).method("other").before(inv -> {}).install();
    System.out.println("growth_install_us=" + (System.nanoTime() - t) / 1000);
    System.out.println("after-growth " + window(20_000, h1, h2));
    agent.shutdown();
  }

  private static void mark(String name) {
    System.out.println("MARK " + name + " " + ManagementFactory.getRuntimeMXBean().getUptime());
  }

  private static String window(int calls, AtomicInteger a, AtomicInteger b) {
    int before = a.get() + b.get();
    long t = System.nanoTime();
    long sum = 0;
    for (int i = 0; i < calls; i++) sum += DynamicPointcutTarget.business(1);
    DynamicPointcutTarget.sink += sum;
    return (a.get() + b.get() - before) + " hits in " + calls + " calls, " + (System.nanoTime() - t) / calls + " ns/call";
  }
}
