package com.github.cc11001100.weavergirl.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.pointcut.PointcutParser;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.core.sampling.SamplingController;
import com.github.cc11001100.weavergirl.core.switches.GlobalInterceptionSwitch;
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
 * A runtime-only pointcut ({@code args(T)}, and by the same mechanism {@code target(T)},
 * {@code this(T)}, {@code if(...)}, {@code cflow(...)}) must fire for a class loaded
 * <em>after</em> install.
 *
 * <p>Two facts are pinned here, both of which were broken before this test existed:
 *
 * <ol>
 *   <li>A definition whose whole selectivity is a runtime condition carries an always-matching
 *       static pointcut, so the definition path has no method name to plan. It used to emit no
 *       plan at all, the class kept no entry shell, and the condition — evaluated only inside
 *       {@code matchRuntime} on a woven call — never ran. {@code args(String)} on its own and
 *       the ordinary {@code execution(...) && args(...)} spelling both selected nothing.
 *   <li>A primitive type name in {@code args()} ({@code int}) never matched: {@code Class.forName}
 *       throws for it, and the fallback compares the literal name against the boxed value's class
 *       ({@code java.lang.Integer}).
 * </ol>
 *
 * <p>The target is defined by a fresh loader after install, so the install-time re-visit of
 * already-loaded classes cannot be what makes the case pass. Its own internal name appears nowhere
 * else in this suite; a class of the same name already loaded by the app loader would make the
 * woven {@code ldc} resolve to that copy, and the transform under test would never run.
 */
class RuntimeOnlyPointcutWeavingTest {

  private static final String TARGET = "argsfixture/RuntimeOnlyTarget";

  private static Instrumentation instrumentation;

  @BeforeAll
  static void attach() {
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable failure) {
      System.out.println("RUNTIME-ONLY-ATTACH-FAILED " + failure);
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
    SamplingController.getInstance().setSamplingRate(1);
    SamplingController.getInstance().resetCounter();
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
    SamplingController.getInstance().setSamplingRate(1);
    SamplingController.getInstance().resetCounter();
  }

  private static void resetGlobalInterceptionSwitch() {
    try {
      Field enabledField = GlobalInterceptionSwitch.class.getDeclaredField("enabled");
      enabledField.setAccessible(true);
      enabledField.setBoolean(null, true);
      Field toggleCountField = GlobalInterceptionSwitch.class.getDeclaredField("toggleCount");
      toggleCountField.setAccessible(true);
      ((java.util.concurrent.atomic.AtomicLong) toggleCountField.get(null)).set(0);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private void defineLate() throws Exception {
    File dir = new File(System.getProperty("java.io.tmpdir"), "wg-runtime-only-" + System.nanoTime());
    assertTrue(dir.mkdirs() || dir.isDirectory());
    String resource = TARGET + ".class";
    File target = new File(dir, resource);
    if (target.getParentFile() != null) {
      target.getParentFile().mkdirs();
    }
    try (InputStream in =
            RuntimeOnlyPointcutWeavingTest.class.getClassLoader().getResourceAsStream(resource)) {
      assertTrue(in != null, "fixture resource missing: " + resource);
      java.nio.file.Files.copy(
          in, target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }
    lateLoader = new URLClassLoader(new URL[] {dir.toURI().toURL()}, getClass().getClassLoader());
  }

  private static Interceptor counting(final AtomicInteger counter) {
    return new Interceptor() {
      @Override
      public void before(MethodInvocation invocation) {
        counter.incrementAndGet();
      }
    };
  }

  private Object invoke(Class<?> target, Object instance, String method, Class<?> param, Object arg)
      throws ReflectiveOperationException {
    try {
      return target.getMethod(method, param).invoke(instance, arg);
    } catch (InvocationTargetException wrapped) {
      throw (ReflectiveOperationException) wrapped.getCause();
    }
  }

  @Test
  void anArgsPointcutRegisteredAfterInstallFiresForAClassLoadedLater() throws Exception {
    installedTransformer = new WeaverTransformer(registry);
    installedTransformer.install(instrumentation, true);

    final AtomicInteger stringHits = new AtomicInteger();
    final AtomicInteger intHits = new AtomicInteger();
    registry.register(
        new InterceptorDefinition(
            "args-string",
            PointcutParser.getInstance().parse("args(java.lang.String)").toPointcut(),
            counting(stringHits)));
    registry.register(
        new InterceptorDefinition(
            "args-int",
            PointcutParser.getInstance().parse("args(int)").toPointcut(),
            counting(intHits)));

    defineLate();
    Class<?> target = lateLoader.loadClass("argsfixture.RuntimeOnlyTarget");
    Constructor<?> constructor = target.getDeclaredConstructor();
    constructor.setAccessible(true);
    Object instance = constructor.newInstance();

    assertEquals("echo:x", invoke(target, instance, "echo", String.class, "x"));
    assertEquals(2, invoke(target, instance, "add", int.class, 1));

    assertTrue(
        stringHits.get() > 0,
        "args(java.lang.String) must fire on echo(String): the runtime condition is decided at "
            + "dispatch, and a definition the definition path emits no plan for never reaches it");
    assertTrue(
        intHits.get() > 0,
        "args(int) must fire on add(int): a primitive type name is boxed at the call site, and "
            + "the runtime check has to resolve it to the wrapper");
  }

  @Test
  void aStandaloneArgsPointcutDoesNotFireOnACallOfAnotherArgumentShape() throws Exception {
    installedTransformer = new WeaverTransformer(registry);
    installedTransformer.install(instrumentation, true);

    final AtomicInteger stringHits = new AtomicInteger();
    registry.register(
        new InterceptorDefinition(
            "args-string-only",
            PointcutParser.getInstance().parse("args(java.lang.String)").toPointcut(),
            counting(stringHits)));

    defineLate();
    Class<?> target = lateLoader.loadClass("argsfixture.RuntimeOnlyTarget");
    Constructor<?> constructor = target.getDeclaredConstructor();
    constructor.setAccessible(true);
    Object instance = constructor.newInstance();

    invoke(target, instance, "add", int.class, 1);
    assertEquals(0, stringHits.get(), "a String watch must not fire on an int argument");
    invoke(target, instance, "echo", String.class, "x");
    assertEquals(1, stringHits.get(), "the same watch fires exactly once on the matching call");
  }

}
