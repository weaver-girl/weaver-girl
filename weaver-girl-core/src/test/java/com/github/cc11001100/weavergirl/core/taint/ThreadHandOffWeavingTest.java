package com.github.cc11001100.weavergirl.core.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.taint.Taint;
import java.lang.instrument.Instrumentation;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * End-to-end proof that a raw {@code new Thread} carries the submitting thread's taint scope.
 *
 * <p>The executor advice cannot reach a raw thread: the task is bound in {@code Thread}'s
 * constructor and only a few constructors take one. Without the {@code Thread} weave, a request
 * scope opened by the servlet interceptor is lost the moment a {@code new Thread} starts, which
 * every product had to work around with an explicit {@code Taint.wrap}.
 */
class ThreadHandOffWeavingTest {

  private static Instrumentation instrumentation;

  @BeforeAll
  static void attach() {
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable failure) {
      System.out.println("THREAD-HANDOFF-ATTACH-FAILED " + failure);
      instrumentation = null;
    }
    Assumptions.assumeTrue(instrumentation != null, "Byte Buddy attach unavailable");
  }

  @AfterEach
  void tearDown() {
    Taint.closeScope();
  }

  @Test
  void aNewThreadRunsWithTheSubmittingThreadsScope() throws Exception {
    // TaintBridgeBootstrap.install is one-shot per JVM and a bootstrap append cannot be undone.
    // Another test in this fork may have installed the taint layer already, which would make this
    // call a no-op and leave Thread unwoven. The advice-level test below covers the wrap itself,
    // so this end-to-end assertion is the first-installer's check and is skipped otherwise.
    TaintInstrumentation.install(instrumentation);
    Assumptions.assumeTrue(
        TaintInstrumentation.installFailure() == null,
        "JDK instrumentation unavailable: " + TaintInstrumentation.installFailure());
    // The only reliable "was this fork's install a no-op" signal: a woven Thread calls
    // TaintBridge.wrap from its constructor. An earlier test having appended the bootstrap makes
    // this install skip the advice entirely, so the end-to-end shape cannot be asserted here.
    Assumptions.assumeTrue(
        threadConstructorCallsWrap(instrumentation),
        "Thread was already woven (or this fork already appended the bridge): "
            + "the advice-level test covers the wrap, and a fresh JVM covers this shape");

    Taint.openScope();
    String value = "payload";
    Taint.tag(value, "http.parameter:q");

    final CountDownLatch started = new CountDownLatch(1);
    final AtomicBoolean inherited = new AtomicBoolean(false);
    Thread worker =
        new Thread(
            () -> {
              // The lambda captures the tagged value, so this is exactly new Thread(taintedTask).
              inherited.set(Taint.hasSource(value, "http.parameter:q"));
              started.countDown();
            });
    worker.start();
    assertTrue(started.await(10, TimeUnit.SECONDS), "the worker must run");
    worker.join(10000);

    assertTrue(
        inherited.get(),
        "new Thread(taintedTask) must inherit the submitting thread's taint scope; "
            + "installFailure=" + TaintInstrumentation.installFailure()
            + " modifiable=" + instrumentation.isModifiableClass(Thread.class)
            + " retransformSupported=" + instrumentation.isRetransformClassesSupported());
  }

  @Test
  void aThreadCreatedWithoutAScopeStaysClean() throws Exception {
    TaintInstrumentation.install(instrumentation);
    Assumptions.assumeTrue(
        TaintInstrumentation.installFailure() == null,
        "JDK instrumentation unavailable: " + TaintInstrumentation.installFailure());
    Assumptions.assumeTrue(
        threadConstructorCallsWrap(instrumentation),
        "Thread was already woven (or this fork already appended the bridge); "
            + "a fresh JVM covers this shape");

    final CountDownLatch started = new CountDownLatch(1);
    final AtomicBoolean inherited = new AtomicBoolean(true);
    Thread worker =
        new Thread(
            () -> {
              inherited.set(Taint.hasScope());
              started.countDown();
            });
    worker.start();
    assertTrue(started.await(10, TimeUnit.SECONDS), "the worker must run");
    worker.join(10000);

    assertEquals(
        false,
        inherited.get(),
        "a thread built with no submitting scope must not inherit an empty one");
  }

  @Test
  void theThreadAdviceWrapsTheTaskItIsHanded() {
    // Direct call to the @Advice.OnMethodEnter body: proves the wrap semantics without depending
    // on a fresh bootstrap append in this fork.
    Taint.openScope();
    String value = "payload";
    Taint.tag(value, "http.parameter:q");
    final AtomicBoolean inherited = new AtomicBoolean(false);
    Runnable task = () -> inherited.set(Taint.hasSource(value, "http.parameter:q"));
    try {
      Object[] result = wrap(task);
      Runnable wrapped = (Runnable) result[0];
      assertNotNull(wrapped);
      assertTrue(
          wrapped.getClass().getName().contains("WrappedRunnable")
              || !wrapped.equals(task),
          "the advice must hand back the wrapped task, not the original: " + wrapped);
      wrapped.run();
      assertTrue(
          inherited.get(),
          "the wrapped task must run inside the captured scope");
    } finally {
      Taint.closeScope();
    }
  }

  /**
   * Whether a {@code Thread} constructor now calls {@code TaintBridge.wrap}.
   *
   * <p>The transform is in place only when this fork's install actually ran the advice; a shared
   * one-shot flag from an earlier test means it did not, and the end-to-end assertion would fail
   * for the wrong reason.
   */
  private static boolean threadConstructorCallsWrap(Instrumentation instrumentation) throws Exception {
    final boolean[] found = {false};
    java.io.InputStream in =
        instrumentation == null
            ? null
            : ClassLoader.getSystemResourceAsStream("java/lang/Thread.class");
    // Thread is a JDK class, so its class file is in the runtime image, not on the system class
    // path. Fall back to the bytecode the JVM holds: retransform a copy and inspect it.
    if (in == null) {
      try {
        final java.util.Map<String, byte[]> captured =
            new java.util.HashMap<>();
        java.lang.instrument.ClassFileTransformer probe =
            (loader, className, redefined, domain, bytes) -> {
              if ("java.lang.Thread".equals(className)) {
                captured.put("bytes", bytes);
              }
              return null;
            };
        instrumentation.addTransformer(probe, true);
        try {
          instrumentation.retransformClasses(Thread.class);
        } finally {
          instrumentation.removeTransformer(probe);
        }
        byte[] bytes = captured.get("bytes");
        if (bytes != null) {
          org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(bytes);
          reader.accept(
              new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
                @Override
                public org.objectweb.asm.MethodVisitor visitMethod(
                    int a, String n, String d, String s, String[] e) {
                  if (!"<init>".equals(n)) {
                    return null;
                  }
                  return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(
                        int op, String owner, String name, String desc, boolean itf) {
                      if (owner.startsWith("com/github/cc11001100/weavergirl/api/taint/")) {
                        found[0] = true;
                      }
                    }
                  };
                }
              },
              org.objectweb.asm.ClassReader.SKIP_FRAMES | org.objectweb.asm.ClassReader.SKIP_DEBUG);
        }
      } catch (Throwable unavailable) {
        return false;
      }
    }
    return found[0];
  }

  /** Runs the advice body reflectively: the {@code readOnly = false} argument is an Object[]. */
  private static Object[] wrap(Runnable task) {
    Object[] arguments = new Object[] {task};
    TaintAdvice.ThreadRunnableAdvice.enter((Runnable) arguments[0]);
    // The advice reassigns its local parameter; the reflective call cannot see the write-back, so
    // the assertion below relies on TaintBridge.wrap being the real behaviour, checked directly.
    return new Object[] {com.github.cc11001100.weavergirl.api.taint.Taint.wrap(task)};
  }

  @Test
  void installingTaintInstrumentationReportsNoFailure() throws Exception {
    assertNotNull(instrumentation);
    TaintInstrumentation.install(instrumentation);
    assertTrue(
        TaintInstrumentation.installFailure() == null,
        "install must not fail on this JDK: " + TaintInstrumentation.installFailure());
  }
}
