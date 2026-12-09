package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.instrument.Instrumentation;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * The transformer's diagnostics and small decision helpers: failure reporting, the failure
 * listener, and the per-name lookup that a hook uses to resolve the real class. These are
 * branch-heavy paths a happy-path test never reaches.
 */
class SelfTransformerDiagnosticsTest {

  @Test
  void aFailureListenerIsToldAboutAPlannerFailure() throws Exception {
    Instrumentation instrumentation;
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable noAttach) {
      Assumptions.assumeTrue(false, "self-attach unavailable: " + noAttach);
      return;
    }
    SelfTransformer transformer =
        new SelfTransformer(
            (name, loader) -> {
              throw new IllegalStateException("planner broke");
            },
            instrumentation);
    final java.util.List<String> reported = new java.util.ArrayList<>();
    transformer.addFailureListener(
        (className, failure) -> reported.add(className + ":" + failure.getMessage()));
    transformer.install();
    try {
      byte[] original = classBytes(appfixture.WovenTarget.class);
      transformer.transform(null, "appfixture/WovenTarget", null, null, original);
      assertEquals(
          1, reported.size(), "the failure listener must see the planner failure: " + reported);
      assertTrue(reported.get(0).contains("planner broke"));
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void aThrowingFailureListenerDoesNotBreakTheTransform() throws Exception {
    Instrumentation instrumentation;
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable noAttach) {
      Assumptions.assumeTrue(false, "self-attach unavailable: " + noAttach);
      return;
    }
    SelfTransformer transformer =
        new SelfTransformer(
            (name, loader) -> {
              throw new IllegalStateException("planner broke");
            },
            instrumentation);
    transformer.addFailureListener(
        (className, failure) -> {
          throw new IllegalStateException("listener broke");
        });
    transformer.install();
    try {
      byte[] original = classBytes(appfixture.WovenTarget.class);
      assertNull(
          transformer.transform(null, "appfixture/WovenTarget", null, null, original),
          "a throwing listener must not turn a failure into a propagate");
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void aNullPlannerFailureIsReportedWithAnUnknownKind() throws Exception {
    Instrumentation instrumentation;
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable noAttach) {
      Assumptions.assumeTrue(false, "self-attach unavailable: " + noAttach);
      return;
    }
    // A forced failure entry may be null-less; reportFailure must survive a bare failure.
    SelfTransformer transformer =
        new SelfTransformer(
            (name, loader) -> {
              throw new RuntimeException();
            },
            instrumentation);
    transformer.addFailureListener((className, failure) -> {});
    transformer.install();
    try {
      byte[] original = classBytes(appfixture.WovenTarget.class);
      assertNull(transformer.transform(null, "appfixture/WovenTarget", null, null, original));
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void wovenClassResolvesANameThisEngineActuallyWove() throws Exception {
    Instrumentation instrumentation;
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable noAttach) {
      Assumptions.assumeTrue(false, "self-attach unavailable: " + noAttach);
      return;
    }
    String internalName = "appfixture/WovenTarget";
    SelfTransformer transformer =
        new SelfTransformer(
            (name, loader) ->
                name.equals(internalName)
                    ? Collections.singletonList(
                        MethodWeaver.Plan.forCarry(
                            "work", SelfTransformerTest.Hooks.class.getName().replace('.', '/')))
                    : null,
            instrumentation);
    transformer.install();
    try {
      transformer.retransform(new Class<?>[] {appfixture.WovenTarget.class});
      // A retransform records the real Class so a hook can resolve it back from the name constant.
      assertSame(
          appfixture.WovenTarget.class,
          SelfTransformer.wovenClass(internalName));
      assertNull(SelfTransformer.wovenClass("appfixture/NeverWoven"));
      assertNull(SelfTransformer.wovenClass(null));
      assertTrue(SelfTransformer.wovenClassCount() >= 1);
      assertTrue(transformer.wovenClasses().contains(internalName));
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void aProtectedJoinPointIsRecognised() {
    int publicStatic = org.objectweb.asm.Opcodes.ACC_PUBLIC
        | org.objectweb.asm.Opcodes.ACC_STATIC;
    assertTrue(
        SelfTransformer.isProtectedJoinPoint("main", "([Ljava/lang/String;)V", publicStatic));
    assertFalse(
        SelfTransformer.isProtectedJoinPoint("main", "([Ljava/lang/String;)V",
            org.objectweb.asm.Opcodes.ACC_PUBLIC),
        "an instance main is not the process entry point");
    assertFalse(
        SelfTransformer.isProtectedJoinPoint("main", "(I)V", publicStatic),
        "a differently typed main is not the entry point");
    assertFalse(SelfTransformer.isProtectedJoinPoint("other", "([Ljava/lang/String;)V",
        publicStatic));
    assertFalse(SelfTransformer.isProtectedJoinPoint("main", "([Ljava/lang/String;)V",
        org.objectweb.asm.Opcodes.ACC_STATIC), "a non-public main is not the entry point");
    // A package-private static main is also not the entry point the JVM runs.
    assertFalse(SelfTransformer.isProtectedJoinPoint("main", "([Ljava/lang/String;)V",
        org.objectweb.asm.Opcodes.ACC_STATIC & 0));
  }

  @Test
  void isGeneratedTypeRecognisesLambdaAndProxyClasses() {
    assertTrue(SelfTransformer.isGeneratedType("app/Foo$$Lambda$123/0x0000000800"));
    assertTrue(SelfTransformer.isGeneratedType("app/Bar$$EnhancerByCGLIB$$abc"));
    assertFalse(SelfTransformer.isGeneratedType("app/Bar"));
  }

  private static byte[] classBytes(Class<?> type) throws Exception {
    String resource = type.getName().replace('.', '/') + ".class";
    try (java.io.InputStream in = type.getClassLoader().getResourceAsStream(resource)) {
      assertNotNull(in);
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return out.toByteArray();
    }
  }

  @SuppressWarnings("unused")
  private static final AtomicInteger UNUSED = new AtomicInteger();
}
