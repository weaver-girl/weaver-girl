package com.github.cc11001100.weavergirl.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.pointcut.PointcutParser;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.core.transformer.WeaverTransformer;
import java.io.File;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Cross-method de-duplication must release its frame on the exit of every call it pushed.
 *
 * <p>De-duplication marks the definitions a woven entry dispatches to as "active on this thread"
 * so several woven hops of one logical call (Clojure's invoke → invokeStatic, Scala's static
 * forwarder → MODULE$) fire once. The frame is pushed at entry and popped at exit. The exit path
 * skips a {@code NOTHING} carrier (its "no work to do" marker) — but an entry whose dispatch view
 * has standard definitions can still return {@code NOTHING} when no exit callback was registered
 * and the MDC bridge wrote nothing. The pop then never ran, so the definition stayed "active"
 * forever on that thread and every later call of the same method was silently dropped.
 *
 * <p>The shape under test is the ordinary one: a hook with only a {@code before} callback. Two
 * calls of the same method on the same thread must each fire it.
 */
class CallFrameReleaseTest {

  private static final String TARGET = "argsfixture/RuntimeOnlyTarget";

  private static Instrumentation instrumentation;

  @BeforeAll
  static void attach() {
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable failure) {
      System.out.println("FRAME-RELEASE-ATTACH-FAILED " + failure);
      instrumentation = null;
    }
    Assumptions.assumeTrue(instrumentation != null, "Byte Buddy attach unavailable");
  }

  private DefaultInterceptorRegistry registry;
  private WeaverTransformer installedTransformer;
  private URLClassLoader lateLoader;

  @BeforeEach
  void setUp() {
    registry = new DefaultInterceptorRegistry();
    InterceptorHolder.setRegistry(registry);
    resetGlobalInterceptionSwitch();
    com.github.cc11001100.weavergirl.core.sampling.SamplingController.getInstance().setSamplingRate(1);
    com.github.cc11001100.weavergirl.core.sampling.SamplingController.getInstance().resetCounter();
  }

  @AfterEach
  void tearDown() {
    if (installedTransformer != null) {
      installedTransformer.unweave();
      installedTransformer = null;
    }
    if (lateLoader != null) {
      try {
        lateLoader.close();
      } catch (Exception ignored) {
        // closed best-effort
      }
      lateLoader = null;
    }
    InterceptorHolder.setRegistry(null);
    resetGlobalInterceptionSwitch();
  }

  private static void resetGlobalInterceptionSwitch() {
    try {
      Field enabledField = com.github.cc11001100.weavergirl.core.switches.GlobalInterceptionSwitch.class.getDeclaredField("enabled");
      enabledField.setAccessible(true);
      enabledField.setBoolean(null, true);
      Field toggleCountField = com.github.cc11001100.weavergirl.core.switches.GlobalInterceptionSwitch.class.getDeclaredField("toggleCount");
      toggleCountField.setAccessible(true);
      ((java.util.concurrent.atomic.AtomicLong) toggleCountField.get(null)).set(0);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void aSecondStaticCallOfTheSameMethodStillFiresTheHook() throws Exception {
    final AtomicInteger hits = new AtomicInteger();
    registry.register(
        new InterceptorDefinition(
            "before-only",
            PointcutParser.getInstance().parse("execution(* argsfixture.RuntimeOnlyTarget.*(..))").toPointcut(),
            new Interceptor() {
              @Override
              public void before(MethodInvocation invocation) {
                hits.incrementAndGet();
              }
            }));

    installedTransformer = new WeaverTransformer(registry);
    installedTransformer.install(instrumentation, true);

    File dir = new File(System.getProperty("java.io.tmpdir"), "wg-frame-" + System.nanoTime());
    assertTrue(dir.mkdirs() || dir.isDirectory());
    File classFile = new File(dir, TARGET + ".class");
    if (classFile.getParentFile() != null) {
      classFile.getParentFile().mkdirs();
    }
    try (InputStream in =
            CallFrameReleaseTest.class.getClassLoader().getResourceAsStream(TARGET + ".class")) {
      assertTrue(in != null, "fixture resource missing");
      java.nio.file.Files.copy(
          in, classFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }
    lateLoader = new URLClassLoader(new URL[] {dir.toURI().toURL()}, getClass().getClassLoader());
    Class<?> target = lateLoader.loadClass("argsfixture.RuntimeOnlyTarget");
    Constructor<?> constructor = target.getDeclaredConstructor();
    constructor.setAccessible(true);
    Object instance = constructor.newInstance();

    int baseline = hits.get();
    invokeAndRecord(target, instance, "add");
    assertEquals(baseline + 1, hits.get(), "the first call fires the before-only hook");
    invokeAndRecord(target, instance, "add");
    assertEquals(
        baseline + 2,
        hits.get(),
        "the second call must fire too: a de-duplication frame that is never released makes every "
            + "later call look like an inner hop of a call that already returned");
    assertEquals(
        0,
        InterceptorHolder.activeCallFrameCount(),
        "no de-duplication frame may outlive the call that pushed it");
  }

  private void invokeAndRecord(Class<?> target, Object instance, String method) throws Exception {
    try {
      target.getMethod(method, int.class).invoke(instance, 1);
    } catch (InvocationTargetException wrapped) {
      throw (Exception) wrapped.getCause();
    }
  }
}
