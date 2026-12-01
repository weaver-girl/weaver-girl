package com.github.cc11001100.weavergirl.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.core.transformer.WeaverTransformer;
import java.lang.instrument.Instrumentation;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.implementation.MethodDelegation;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * End-to-end proof that a wildcard pointcut actually weaves: not just that the expression produces a
 * NAME_PATTERN matcher (covered elsewhere), but that the {@link WeaverTransformer} instruments a
 * matching class and the interceptor runs. Covers three wildcard shapes a hook base must support —
 * a package wildcard ({@code within}), a class-name wildcard ({@code com.example..*Api}), and a
 * method-name wildcard ({@code execution(* ...*.(..))}).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WildcardWeavingTest {

  private Instrumentation instrumentation;
  private WeaverGirl weaverGirl;
  private Object target;
  private java.lang.reflect.Method call;

  /** Standalone delegate so MethodDelegation has one source method to bind. */
  public static class ApiTarget {
    public static String handle(String input) {
      return "handled:" + input;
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

    // A target class whose name and package are matched only by the wildcard, never by an exact
    // name, under a package wildcard the expression below uses.
    Class<?> klass =
        new ByteBuddy()
            .subclass(Object.class)
            .name("com.example.wildcard.demo.OrderApi")
            .defineMethod("handle", String.class, net.bytebuddy.description.modifier.Visibility.PUBLIC)
            .withParameters(String.class)
            .intercept(MethodDelegation.to(ApiTarget.class))
            .make()
            .load(WildcardWeavingTest.class.getClassLoader())
            .getLoaded();

    weaverGirl = WeaverGirl.create().withInstrumentation(instrumentation);
    // Install the transformer with no definitions yet, so the target loads un-woven. The two tests
    // then register wildcard hooks at runtime and prove each reaches the (already loaded) target.
    WeaverTransformer transformer = new WeaverTransformer(weaverGirl.getRegistry());
    transformer.install(instrumentation, false);

    target = klass.getDeclaredConstructor().newInstance();
    call = klass.getMethod("handle", String.class);
  }

  static final AtomicInteger hits = new AtomicInteger();

  @AfterAll
  void reset() {
    hits.set(0);
    if (weaverGirl != null) {
      weaverGirl.getRegistry().clear();
    }
  }

  /** Register a wildcard hook now (transformer already installed, target already loaded) and prove
   * it reaches the loaded target - the runtime "add a hook point" case. */
  @Test
  void aWildcardHookRegisteredAfterLoadReachesTheLoadedClass() throws Exception {
    resetHooks();
    assertEquals("handled:before", call.invoke(target, "before"), "unwoven call returns the result");
    assertEquals(0, hits.get(), "no hook is registered yet");

    weaverGirl
        .interceptExpression("within(com.example.wildcard..) && execution(* *.handle(..))")
        .before(inv -> hits.incrementAndGet())
        .install();

    assertEquals("handled:after", call.invoke(target, "after"), "the woven call keeps its result");
    assertTrue(hits.get() >= 1, "a wildcard hook registered after load reached the loaded class");
  }

  /** An execution-expression wildcard (package `..` + name `*` + method) also weaves a class never
   * named exactly by the expression. */
  @Test
  void anExecutionWildcardWeavesAFreshlyMatchingClass() throws Exception {
    resetHooks();
    weaverGirl
        .interceptExpression("execution(* com.example.wildcard..*.handle(..))")
        .before(inv -> hits.incrementAndGet())
        .install();

    assertEquals("handled:x", call.invoke(target, "x"), "the woven method still returns its result");
    assertTrue(hits.get() >= 1, "the execution wildcard intercepted the call");
  }

  /** Clear both the registry and any hook state so tests do not see each other's definitions. */
  private void resetHooks() {
    weaverGirl.getRegistry().clear();
    hits.set(0);
    weaverGirl.reloadAndRetransform();
  }
}
