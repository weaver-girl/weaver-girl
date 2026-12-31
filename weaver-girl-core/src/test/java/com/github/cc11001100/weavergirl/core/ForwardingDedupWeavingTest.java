package com.github.cc11001100.weavergirl.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.cc11001100.weavergirl.core.transformer.WeaverTransformer;
import java.lang.instrument.Instrumentation;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.implementation.FixedValue;
import net.bytebuddy.implementation.MethodDelegation;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * Cross-method de-duplication, the shape every dynamically compiled JVM language generates: one
 * logical call forwarded through several woven methods (a Clojure fn's {@code invoke} delegating
 * to {@code invokeStatic}, a Scala companion's static forwarder calling its {@code MODULE$}
 * instance).
 *
 * <p>A single definition that selects both methods must fire once per logical call, not once per
 * hop. {@code -Dweavergirl.interceptor.dedup=false} restores the per-hop count.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ForwardingDedupWeavingTest {

  private Instrumentation instrumentation;
  private WeaverGirl weaverGirl;
  private Class<?> forwarder;

  /** The delegating target: entry calls inner, so one call traverses two woven methods. */
  public static final class Forwarding {
    public static String entry(String in) {
      return inner(in);
    }

    public static String inner(String in) {
      return in;
    }
  }

  @BeforeAll
  void install() throws Exception {
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable unavailable) {
      instrumentation = null;
    }
    Assumptions.assumeTrue(instrumentation != null, "Byte Buddy attach unavailable");

    // entry(String) forwards to inner(String): two woven methods, one logical call.
    forwarder =
        new ByteBuddy()
            .subclass(Object.class)
            .name("com.example.shapes.Forwarder")
            .defineMethod("entry", String.class, 1 | 0x0008)
            .withParameters(String.class)
            .intercept(MethodDelegation.to(Forwarding.class))
            .defineMethod("inner", String.class, 1 | 0x0008)
            .withParameters(String.class)
            .intercept(FixedValue.argument(0))
            .make()
            .load(ForwardingDedupWeavingTest.class.getClassLoader())
            .getLoaded();

    weaverGirl = WeaverGirl.create().withInstrumentation(instrumentation);
    new WeaverTransformer(weaverGirl.getRegistry()).install(instrumentation, false);
  }

  @AfterAll
  void detach() {
    if (weaverGirl != null) {
      weaverGirl.unweave();
      weaverGirl.shutdown();
    }
  }

  @Test
  void oneLogicalCallThroughTwoWovenMethodsFiresOnce() throws Exception {
    AtomicInteger hits = new AtomicInteger();
    weaverGirl
        .intercept("com.example.shapes.Forwarder")
        .anyMethod()
        .before(inv -> hits.incrementAndGet())
        .install();

    java.lang.reflect.Method entry = forwarder.getDeclaredMethod("entry", String.class);
    for (int i = 0; i < 3; i++) {
      assertEquals("x", entry.invoke(null, "x"));
    }
    assertEquals(
        3,
        hits.get(),
        "entry -> inner is one logical call: the same definition must fire once, not once per hop");
  }
}
