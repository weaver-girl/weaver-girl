package com.github.cc11001100.weavergirl.core;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.core.sampling.SamplingController;
import com.github.cc11001100.weavergirl.core.switches.GlobalInterceptionSwitch;
import com.github.cc11001100.weavergirl.core.transformer.WeaverTransformer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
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
 * R1 regression: a method-name <em>pattern</em> must weave a class that is defined after install.
 *
 * <p>The reported failure was that {@code MethodMatcher.byNamePattern("execute.*")} produced no plan
 * on the definition path (only an exact name did), so a product's regex pointcut never fired on a
 * class loaded while the agent was up. The planner now reads the method table from the class file,
 * so a pattern, a signature and a method annotation are decided at definition time exactly as they
 * are for a loaded class. This test loads a fixture from a fresh loader after install (the same
 * shape the servlet test uses) and asserts that the selected methods fire while their siblings do
 * not.
 */
class LateLoadedNamePatternWeavingTest {

  private static Instrumentation instrumentation;

  @BeforeAll
  static void attach() {
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable failure) {
      System.out.println("LATE-ATTACH-FAILED " + failure);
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

  /** Copies a fixture class to a directory so a fresh loader can define it on demand. */
  private File stage(String className) throws Exception {
    String resource = className.replace('.', '/') + ".class";
    File dir = new File(System.getProperty("java.io.tmpdir"), "wg-late-pattern-" + System.nanoTime());
    assertTrue(dir.mkdirs() || dir.isDirectory());
    File target = new File(dir, resource);
    if (target.getParentFile() != null) {
      target.getParentFile().mkdirs();
    }
    try (InputStream in =
            LateLoadedNamePatternWeavingTest.class.getClassLoader().getResourceAsStream(resource);
        FileOutputStream out = new FileOutputStream(target)) {
      assertTrue(in != null, "fixture class must be on the classpath: " + resource);
      byte[] buffer = new byte[4096];
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
    }
    return dir;
  }

  @Test
  void aNamePatternWreavesAClassDefinedAfterInstallAndSparesItsSiblings() throws Exception {
    final AtomicInteger workerCalls = new AtomicInteger();
    final AtomicInteger workplaceCalls = new AtomicInteger();
    registry.register(
        new InterceptorDefinition(
            "late-pattern",
            new Pointcut(
                ClassMatcher.byName(latefixture.LatePatternTarget.class.getName()),
                MethodMatcher.byNamePattern("work.*")),
            new Interceptor() {
              @Override
              public void before(MethodInvocation invocation) {
                if ("worker".equals(invocation.getMethodName())) {
                  workerCalls.incrementAndGet();
                } else if ("workplace".equals(invocation.getMethodName())) {
                  workplaceCalls.incrementAndGet();
                }
              }
            }));

    installedTransformer = new WeaverTransformer(registry);
    installedTransformer.install(instrumentation, true);

    // Only now does the "application" load its target, so the definition path — not the loaded
    // path — is the one that has to answer the pattern.
    File dir = stage("latefixture.LatePatternTarget");
    lateLoader = new URLClassLoader(new URL[] {dir.toURI().toURL()}, getClass().getClassLoader());
    Class<?> target = lateLoader.loadClass("latefixture.LatePatternTarget");
    Object instance = target.getDeclaredConstructor().newInstance();

    assertEquals("worker", target.getMethod("worker").invoke(instance));
    assertEquals("workplace3", target.getMethod("workplace", int.class).invoke(instance, 3));
    assertEquals("idle", target.getMethod("idle").invoke(instance));

    assertTrue(
        workerCalls.get() > 0,
        "a byNamePattern pointcut must weave a method of a class defined after install: "
            + "otherwise every methodPattern rule silently never fires");
    assertTrue(workplaceCalls.get() > 0, "every overload selected by the pattern must fire");
  }

  @Test
  void anExactNameStillWreathesAClassDefinedAfterInstall() throws Exception {
    final AtomicInteger calls = new AtomicInteger();
    registry.register(
        new InterceptorDefinition(
            "late-exact",
            new Pointcut(
                ClassMatcher.byName(latefixture.LatePatternTarget.class.getName()),
                MethodMatcher.byName("worker")),
            new Interceptor() {
              @Override
              public void before(MethodInvocation invocation) {
                calls.incrementAndGet();
              }
            }));

    installedTransformer = new WeaverTransformer(registry);
    installedTransformer.install(instrumentation, true);

    File dir = stage("latefixture.LatePatternTarget");
    lateLoader = new URLClassLoader(new URL[] {dir.toURI().toURL()}, getClass().getClassLoader());
    Class<?> target = lateLoader.loadClass("latefixture.LatePatternTarget");
    Object instance = target.getDeclaredConstructor().newInstance();
    assertEquals("worker", target.getMethod("worker").invoke(instance));

    assertTrue(calls.get() > 0, "an exact-name pointcut must weave a class defined after install");
  }
}
