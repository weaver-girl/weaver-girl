package com.github.cc11001100.weavergirl.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A class loaded <em>after</em> the transformer installed must still be woven when its pointcut
 * uses a class matcher that can only be decided against the loaded type ({@code byInterface},
 * {@code bySuperClass}, {@code byAnnotation}).
 *
 * <p>This is exactly the shape an IAST/Servlet plugin uses: {@code bySuperClass(HttpServlet)}. The
 * definition path cannot answer "is this a subclass of X" from a name, and the install-time
 * retransform scan has already finished by the time the application loads the servlet. So a class
 * that first loads after install would be woven only if the engine answers the matcher when the
 * class is defined — which it cannot do without loading the class — or re-visits it once the type
 * is available. This test proves which happens.
 */
class LateLoadedInterfaceMatcherWeavingTest {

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
    String resource = className + ".class";
    File dir = new File(System.getProperty("java.io.tmpdir"), "wg-late-" + System.nanoTime());
    assertTrue(dir.mkdirs() || dir.isDirectory());
    int slash = className.lastIndexOf('/');
    File target =
        slash < 0
            ? new File(dir, resource)
            : new File(new File(dir, className.substring(0, slash)), className.substring(slash + 1) + ".class");
    if (target.getParentFile() != null) {
      target.getParentFile().mkdirs();
    }
    try (InputStream in =
            LateLoadedInterfaceMatcherWeavingTest.class.getClassLoader().getResourceAsStream(resource);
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
  void aClassLoadedAfterInstallIsWovenForAMultiLevelSuperclassMatcher() throws Exception {
    final AtomicInteger calls = new AtomicInteger();
    registry.register(
        new InterceptorDefinition(
            "late-superclass",
            new Pointcut(
                ClassMatcher.bySuperClass(latefixture.LateBase.class.getName()),
                MethodMatcher.byName("ping")),
            new Interceptor() {
              @Override
              public void before(MethodInvocation invocation) {
                calls.incrementAndGet();
              }
            }));

    installedTransformer = new WeaverTransformer(registry);
    installedTransformer.install(instrumentation, true);

    // Loaded after install; the matcher names LateBase, two levels up the chain.
    File dir = stage("latefixture/LateHandleServlet");
    lateLoader = new URLClassLoader(new URL[] {dir.toURI().toURL()}, getClass().getClassLoader());
    Class<?> late = lateLoader.loadClass("latefixture.LateHandleServlet");
    Object instance = late.getDeclaredConstructor().newInstance();
    assertEquals("middle", late.getMethod("handle").invoke(instance));
    assertEquals("pong", late.getMethod("ping").invoke(instance));

    assertTrue(
        calls.get() > 0,
        "a class loaded after install must be woven when a superclass two levels up matches: "
            + "a framework handler's real shape");
  }

  @Test
  void aClassLoadedAfterInstallIsWovenForAnInterfaceMatcher() throws Exception {
    final AtomicInteger calls = new AtomicInteger();
    registry.register(
        new InterceptorDefinition(
            "late-interface",
            new Pointcut(
                ClassMatcher.byInterface(latefixture.LateContract.class.getName()),
                MethodMatcher.byName("ping")),
            new Interceptor() {
              @Override
              public void before(MethodInvocation invocation) {
                calls.incrementAndGet();
              }
            }));

    installedTransformer = new WeaverTransformer(registry);
    installedTransformer.install(instrumentation, true);

    // Only now does the "application" load a class implementing the marker interface.
    File dir = stage("latefixture/LateServlet");
    lateLoader = new URLClassLoader(new URL[] {dir.toURI().toURL()}, getClass().getClassLoader());
    Class<?> late = lateLoader.loadClass("latefixture.LateServlet");
    Object instance = late.getDeclaredConstructor().newInstance();
    assertEquals("pong", late.getMethod("ping").invoke(instance));

    assertTrue(
        calls.get() > 0,
        "a class loaded after install must still be woven for a byInterface matcher: "
            + "otherwise every servlet-style plugin silently stops firing");
  }
}
