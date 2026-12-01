package com.github.cc11001100.weavergirl.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
 * End to end: an {@code execution(retType Class.method(..))} expression whose return type is
 * concrete weaves only methods that return that type, not a same-named method that returns another.
 * The transformer narrows the ByteBuddy matcher with {@code returns(...)} from the expression, which
 * the name/signature matcher alone would not do.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReturnTypeWeavingTest {

  private Instrumentation instrumentation;
  private WeaverGirl weaverGirl;
  private Object target;
  private java.lang.reflect.Method stringCall;
  private java.lang.reflect.Method intCall;

  static final AtomicInteger hits = new AtomicInteger();

  /** Standalone delegate methods; each target method binds to the one whose name matches. */
  public static class Delegate {
    public static String value() {
      return "s";
    }

    public static int count() {
      return 7;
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

    Class<?> klass =
        new ByteBuddy()
            .subclass(Object.class)
            .name("com.example.rettype.Target")
            .defineMethod("value", String.class, net.bytebuddy.description.modifier.Visibility.PUBLIC)
            .intercept(MethodDelegation.to(Delegate.class))
            .defineMethod("count", int.class, net.bytebuddy.description.modifier.Visibility.PUBLIC)
            .intercept(MethodDelegation.to(Delegate.class))
            .make()
            .load(ReturnTypeWeavingTest.class.getClassLoader())
            .getLoaded();

    weaverGirl = WeaverGirl.create().withInstrumentation(instrumentation);
    WeaverTransformer transformer = new WeaverTransformer(weaverGirl.getRegistry());
    transformer.install(instrumentation, false);
    // Select both methods by name but constrain to a String return type: only value() must weave.
    weaverGirl
        .interceptExpression("execution(java.lang.String com.example.rettype.Target.*(..))")
        .before(inv -> hits.incrementAndGet())
        .install();

    target = klass.getDeclaredConstructor().newInstance();
    stringCall = klass.getMethod("value");
    intCall = klass.getMethod("count");
  }

  @AfterAll
  void reset() {
    hits.set(0);
    if (weaverGirl != null) {
      weaverGirl.getRegistry().clear();
    }
  }


  @Test
  void onlyTheMethodWithTheDeclaredReturnTypeIsWoven() throws Exception {
    hits.set(0);
    assertEquals("s", stringCall.invoke(target), "value() still returns its real result");
    assertEquals(1, hits.get(), "a String-returning method is woven by execution(String ...)");

    assertEquals(7, intCall.invoke(target), "count() still returns its real result");
    assertEquals(1, hits.get(),
        "an int-returning method is not woven by an execution(String ...) expression");
  }
}
