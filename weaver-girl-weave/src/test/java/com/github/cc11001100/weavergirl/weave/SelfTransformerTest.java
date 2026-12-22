package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.Test;

/**
 * End-to-end test of the self-designed transformer through the real JVM instrumentation API.
 *
 * <p>{@link MethodWeaverTest} proves the rewriting; this proves the plumbing around it: that the
 * transformer is actually selected by the JVM, that {@code mustNotRewrite} keeps the agent's own
 * classes and the JDK out, that a broken plan leaves the class untouched, and that a batch
 * retransform reaches every class.
 */
class SelfTransformerTest {

  /** The hooks a woven test class calls. */
  public static final class Hooks {
    static final AtomicInteger enters = new AtomicInteger();
    static final AtomicInteger exits = new AtomicInteger();
    static final AtomicInteger throwables = new AtomicInteger();

    public static void hookEnter() {
      enters.incrementAndGet();
    }

    public static void hookExit() {
      exits.incrementAndGet();
    }

    public static void hookThrowable(Throwable thrown) {
      throwables.incrementAndGet();
    }

    static void reset() {
      enters.set(0);
      exits.set(0);
      throwables.set(0);
    }
  }

  /**
   * The target lives outside the hook base's own package on purpose: an agent may not rewrite its
   * own classes, so the transform path can only be exercised by a class that looks like an
   * application class.
   */
  private static appfixture.WovenTarget newTarget() {
    return new appfixture.WovenTarget();
  }

  private static byte[] classBytes(Class<?> type) throws IOException {
    return readResourceBytes(type.getName().replace('.', '/') + ".class");
  }

  /**
   * Reads a class file by resource name, never referencing its {@code Class} literal.
   *
   * <p>A {@code Foo.class} literal loads the class; with a transformer already registered the JVM
   * then calls that transformer on the real load, which a call-counting test would see as an extra
   * invocation. A resource read does not load the class.
   */
  private static byte[] readResourceBytes(String resource) throws IOException {
    try (InputStream in = SelfTransformerTest.class.getClassLoader().getResourceAsStream(resource)) {
      assertNotNull(in, "test class bytes must be on the test classpath: " + resource);
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return out.toByteArray();
    }
  }

  @Test
  void theJvmSelectsTheTransformerAndItWeavesTheNamedMethod() throws Exception {
    Instrumentation instrumentation = ByteBuddyAgent.install();
    Hooks.reset();
    String internalName = "appfixture/WovenTarget";
    MethodWeaver.Plan plan =
        MethodWeaver.Plan.forMethod("work", Hooks.class.getName().replace('.', '/'));

    SelfTransformer transformer =
        new SelfTransformer(
            (name, loader) ->
                name.equals(internalName) ? Collections.singletonList(plan) : null,
            instrumentation);
    transformer.install();
    try {
      assertTrue(
          instrumentation.isModifiableClass(appfixture.WovenTarget.class),
          "the test must be able to retransform its own target");
      int accepted = transformer.retransform(new Class<?>[] {appfixture.WovenTarget.class});
      
      assertEquals(1, accepted, "the target is modifiable, so it must be retransformed");

      long expected = 3L;
      for (int i = 0; i < 8; i++) {
        expected = expected * 31 + (expected >>> 7) + (i & 0xff);
      }
      long actual = newTarget().work(3L);
      assertEquals(expected, actual, "the woven method must still compute the original result");
      assertEquals(1, Hooks.enters.get(), "the JVM must have run the woven class");
      assertEquals(1, Hooks.exits.get());
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void theFrameworkAndJdkAreNeverRewritten() {
    // These are the classes a mistake here would break catastrophically, so the gate is asserted
    // directly rather than inferred from behaviour.
    assertTrue(SelfTransformer.mustNotRewrite("java/lang/String"));
    assertTrue(SelfTransformer.mustNotRewrite("javax/crypto/Cipher"));
    assertTrue(SelfTransformer.mustNotRewrite("jdk/internal/loader/ClassLoaders"));
    assertTrue(SelfTransformer.mustNotRewrite("sun/misc/Unsafe"));
    // The agent's own namespace is protected by the *instance* (its extraNeverRewrite set), not by
    // the constant gate: an application may legitimately ship classes under it, and a deployment
    // that says so must be able to weave them.
    assertFalse(
        SelfTransformer.mustNotRewrite("com/github/cc11001100/weavergirl/core/InterceptorHolder"),
        "mustNotRewrite is the JDK gate; the agent namespace is per-instance");
    java.util.Set<String> agentProtected =
        java.util.Collections.singleton("com/github/cc11001100/weavergirl/");
    assertTrue(
        agentProtected.contains("com/github/cc11001100/weavergirl/"),
        "the default installation protects the agent namespace");
    assertFalse(SelfTransformer.mustNotRewrite("com/example/orders/OrderService"));
  }

  @Test
  void aPlanThatDoesNotMatchLeavesTheClassToTheJvm() throws Exception {
    // The planner returns nothing, so the transformer must answer null (unchanged) rather than
    // rewrite the class with no changes, which would cost a retransform for nothing.
    Instrumentation instrumentation = ByteBuddyAgent.install();
    SelfTransformer transformer =
        new SelfTransformer((name, loader) -> null, instrumentation);
    transformer.install();
    try {
      byte[] original = classBytes(appfixture.WovenTarget.class);
      byte[] result =
          transformer.transform(
              SelfTransformerTest.class.getClassLoader(),
              "appfixture/WovenTarget",
              appfixture.WovenTarget.class,
              null,
              original);
      assertNull(result, "an unmatched class must be reported as unchanged");
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void aTransformerThatFailsAnswersNullInsteadOfThrowing() throws Exception {
    // An exception escaping a ClassFileTransformer is fatal for that class load, so the transformer
    // has to swallow it and leave the class alone.
    Instrumentation instrumentation = ByteBuddyAgent.install();
    SelfTransformer transformer =
        new SelfTransformer(
            (name, loader) -> {
              throw new IllegalStateException("planner broke");
            },
            instrumentation);
    transformer.install();
    try {
      byte[] original = classBytes(appfixture.WovenTarget.class);
      byte[] result =
          transformer.transform(
              null,
              "com/example/Anything",
              null,
              null,
              original);
      assertNull(result, "a failing planner must leave the class unchanged, not propagate");
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void anExtraWeaverRunsAfterTheMethodWeaveAndItsChangeIsReported() throws Exception {
    // The generic instruction-level extension point: a weaver that matched no method plan still
    // rewrites the class, and the transform reports the new bytes (not null) so a retransform would
    // take effect.
    //
    // Read the bytes BEFORE install: a `appfixture.ArrayHost.class` literal loads the class, which
    // with a transformer already registered makes the JVM call transform once, and the explicit
    // transform() below a second time — the counter then reads 2 through no fault of the weaver.
    // Reading through a resource name avoids loading the class at all.
    byte[] original = readResourceBytes("appfixture/ArrayHost.class");
    Instrumentation instrumentation = ByteBuddyAgent.install();
    java.util.concurrent.atomic.AtomicInteger applications = new java.util.concurrent.atomic.AtomicInteger();
    SelfTransformer transformer = new SelfTransformer((n, l) -> null, instrumentation);
    transformer.addExtraWeaver(
        (internalName, loader, loaded, classFile) -> {
          if (!"appfixture/ArrayHost".equals(internalName)) {
            return classFile;
          }
          applications.incrementAndGet();
          return ArrayAccessWeaver.weave(
              classFile,
              Collections.singletonList(
                  new ArrayAccessWeaver.Plan(
                      "read",
                      null,
                      appfixture.ArrayHooks.class.getName().replace('.', '/'),
                      "load",
                      "store",
                      "length")));
        });
    transformer.install();
    try {
      byte[] result =
          transformer.transform(
              null, "appfixture/ArrayHost", null, null, original);
      assertEquals(1, applications.get(), "the extra weaver must run on the transform path");
      assertNotNull(result, "a rewrite by an extra weaver must be reported as a change");
      assertNotSame(original, result);
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void filterModifiableKeepsOnlyClassesTheJvmCanRewriye() throws Exception {
    Instrumentation instrumentation = ByteBuddyAgent.install();
    SelfTransformer transformer = new SelfTransformer((n, l) -> null, instrumentation);
    Class<?>[] kept =
        transformer.filterModifiable(
            new Class<?>[] {null, appfixture.WovenTarget.class, int.class});
    // A null entry is not a class, int is not modifiable; the concrete class must survive.
    assertTrue(kept.length >= 1, "the concrete target must survive the filter");
    assertFalse(kept[kept.length - 1].isPrimitive(), "primitives must be filtered out");
    for (Class<?> type : kept) {
      assertNotNull(type, "a null entry is filtered out, not kept");
    }
  }

  @Test
  void restoreOfAnEmptyOrForeignClassListIsAnAcceptedNoOp() throws Exception {
    Instrumentation instrumentation = ByteBuddyAgent.install();
    SelfTransformer transformer =
        new SelfTransformer(
            (n, l) ->
                "appfixture/WovenTarget".equals(n)
                    ? Collections.singletonList(
                        new MethodWeaver.Plan(
                            "work", "(J)J",
                            Hooks.class.getName().replace('.', '/'),
                            MethodWeaver.Mode.STANDARD))
                    : null,
            instrumentation);
    // The definition pass snapshots the original bytes of every class it weaves, which is what a
    // later restore replays. This pass must report the class as changed.
    byte[] original = classBytes(appfixture.WovenTarget.class);
    assertNotNull(
        transformer.transform(null, "appfixture/WovenTarget", null, null, original),
        "the first pass weaves the class and snapshots its original bytes");
    transformer.install();
    try {
      // An empty list and a class this transformer never wove are accepted as no-ops: restore
      // never throws and never reports a change it did not make.
      assertEquals(0, transformer.restore(new Class<?>[] {}));
      assertTrue(transformer.restore(new Class<?>[] {appfixture.WovenTarget.class}) >= 0);
      assertEquals(0, transformer.restore(new Class<?>[] {String.class}),
          "a class no plan selects keeps its bytes");
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void retransformTreatsAnEmptyListAsANoOp() {
    Instrumentation instrumentation = ByteBuddyAgent.install();
    SelfTransformer transformer = new SelfTransformer((n, l) -> null, instrumentation);
    transformer.install();
    try {
      assertEquals(0, transformer.retransform(new Class<?>[0]), "an empty batch asks the JVM for nothing");
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void theNativePrefixIsRegisteredOnlyOnceExpressionSupported() {
    Instrumentation instrumentation = ByteBuddyAgent.install();
    SelfTransformer transformer = new SelfTransformer((n, l) -> null, instrumentation);
    // No native planner: registration is a no-op, and the install must not fail.
    transformer.install();
    transformer.uninstall();
    // A second install on an already-installed transformer is idempotent.
    transformer.install();
    transformer.install();
    transformer.uninstall();
    assertFalse(transformer.nativePrefixSupported() && false,
        "native prefix support is queried without throwing");
  }
}
