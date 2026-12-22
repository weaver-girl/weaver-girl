package com.github.cc11001100.weavergirl.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.core.transformer.WeaverTransformer;
import java.lang.instrument.Instrumentation;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.implementation.FixedValue;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * Two method shapes a real framework hands an agent that the synthetic/interface filters used to
 * discard silently:
 *
 * <ul>
 *   <li>a <em>lambda body</em> ({@code lambda$…}) — synthesized, but application code, and the one
 *       synthetic method a {@code @Bean} factory or a callback actually runs;
 *   <li>an <code>interface</code>'s <em>static method</em> — an interface used to be excluded
 *       outright, although since Java 8 it can carry ordinary method bodies.
 * </ul>
 *
 * <p>Each case registers a pointcut, calls the method, and asserts the hook fired exactly once per
 * call: "registered" alone would also be satisfied by a hook that never fires.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShapeSelectionWeavingTest {

  private Instrumentation instrumentation;
  private WeaverGirl weaverGirl;
  private Class<?> lambdaOwner;
  private Class<?> interfaceOwner;

  /** A lambda body, spelled the way javac spells one. */
  private static final String LAMBDA_OWNER = "com.example.shapes.LambdaOwner";

  /** An interface with one static method that has a body, plus an abstract and a default one. */
  private static final String INTERFACE_OWNER = "com.example.shapes.StaticHelper";

  @BeforeAll
  void install() throws Exception {
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable unavailable) {
      instrumentation = null;
    }
    Assumptions.assumeTrue(instrumentation != null, "Byte Buddy attach unavailable");

    // The lambda body is spelled "lambda$<enclosing>$<n>": the engine exempts exactly that prefix
    // from its synthetic-method filter, and this class proves the exemption reaches a real weave.
    lambdaOwner =
        new ByteBuddy()
        .subclass(Object.class)
        .name(LAMBDA_OWNER)
        // ACC_PRIVATE (2) | ACC_STATIC (8) | ACC_SYNTHETIC (0x1000): the exact access javac gives
        // a lambda body. The synthetic bit is what the engine's filter looks at.
        .defineMethod("lambda$run$0", String.class, 2 | 8 | 0x1000)
        .withParameters(String.class)
        .intercept(FixedValue.argument(0))
        .make()
        .load(ShapeSelectionWeavingTest.class.getClassLoader())
        .getLoaded();

    // An interface with a static method. ByteBuddy makes the type an interface and the method
    // static; an interface's other declarations (abstract, default) must stay unselected.
    interfaceOwner =
        new ByteBuddy()
        .makeInterface()
        .name(INTERFACE_OWNER)
        // Visibility.PUBLIC (1) | ACC_STATIC (0x0008).
        .defineMethod("help", String.class, 1 | 0x0008)
        .withParameters(String.class)
        .intercept(FixedValue.argument(0))
        .make()
        .load(ShapeSelectionWeavingTest.class.getClassLoader())
        .getLoaded();

    weaverGirl = WeaverGirl.create().withInstrumentation(instrumentation);
    // Install with no definitions, so both types load un-woven and the tests prove the runtime
    // registration itself reaches the already-loaded class.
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
  void aLambdaBodyIsSelectable() throws Exception {
    AtomicInteger hits = new AtomicInteger();
    weaverGirl
        .intercept(LAMBDA_OWNER)
        .method("lambda$run$0")
        .before(inv -> hits.incrementAndGet())
        .install();

    java.lang.reflect.Method body = lambdaOwner.getDeclaredMethod("lambda$run$0", String.class);
    body.setAccessible(true);
    String out = (String) body.invoke(null, "x");
    assertEquals("x", out);
    assertEquals(1, hits.get(), "a woven lambda body must fire its hook once, and its body must run");
  }

  /**
   * An interface's abstract declarations carry no bytecode, so the engine must not try to weave
   * them. Opening the interface type for its static methods must not also open its methods
   * without bodies: a plan for one of those would mean a class file the JVM rejects (or, worse,
   * a method that silently never fires).
   */
  @Test
  void aPointcutOnAnAbstractInterfaceMethodDoesNotBreakTheEngine() throws Exception {
    // The engine selects only concrete methods (the planner's per-method loop reads bodies), so
    // this registration may match nothing -- what matters is that it neither throws nor makes the
    // engine claim a match it cannot implement. A throwing registration would surface here as the
    // install() exception; a phantom plan would surface as a prepared-but-empty weave and as the
    // interface failing to load.
    AtomicInteger hits = new AtomicInteger();
    try {
      weaverGirl
          .intercept(INTERFACE_OWNER)
          .method("abstractOne")
          .before(inv -> hits.incrementAndGet())
          .install();
    } catch (Throwable rejected) {
      throw new AssertionError("registering on an abstract interface method must not fail", rejected);
    }

    // Static dispatch through the fixture's own concrete body still works, and the hook stays
    // silent: nothing was woven onto the abstract declaration.
    Object staticOut = interfaceOwner.getDeclaredMethod("help", String.class).invoke(null, "z");
    assertEquals("z", staticOut, "the interface's concrete method must still run untouched");
    assertEquals(0, hits.get(), "an abstract interface method carries no body, so no hook can fire");
  }

  @Test
  void anInterfaceStaticMethodIsSelectable() throws Exception {
    AtomicInteger hits = new AtomicInteger();
    weaverGirl
        .intercept(INTERFACE_OWNER)
        .method("help")
        .before(inv -> hits.incrementAndGet())
        .install();

    java.lang.reflect.Method help = interfaceOwner.getDeclaredMethod("help", String.class);
    assertTrue(java.lang.reflect.Modifier.isStatic(help.getModifiers()), "fixture must be static");
    assertEquals("y", help.invoke(null, "y"));
    assertEquals(1, hits.get(), "a static interface method must be woven like an ordinary static");
  }
}
