package com.github.cc11001100.weavergirl.agent.classloader;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Method;
import java.net.URL;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Locks in the isolation contract of the agent's class loader: the bridge/API classes resolve
 * parent-first (one Class object across the isolated/system boundary, so the inlined advice sees the
 * registry the isolated engine wrote), and the agent body is resolved child-first.
 *
 * <p>The set membership is the part that matters — getting it wrong makes interception silently
 * stop with no error — so these assertions read it directly rather than only exercising loads.
 */
class AgentClassLoaderTest {

  private static AgentClassLoader loader() {
    // An empty URL set is enough: every class this test asks about is on the parent, so the
    // parent-first decision is what is under test.
    return new AgentClassLoader(new URL[0], AgentClassLoaderTest.class.getClassLoader());
  }

  /** The parent-first decision this loader makes for {@code name}, read through the real method. */
  private static boolean parentFirst(String name) throws Exception {
    Method m = AgentClassLoader.class.getDeclaredMethod("isParentFirst", String.class);
    m.setAccessible(true);
    return (Boolean) m.invoke(null, name);
  }

  @Test
  void thePublicApiResolvesParentFirst() throws Exception {
    assertTrue(parentFirst("com.github.cc11001100.weavergirl.api.interceptor.Interceptor"));
    assertTrue(parentFirst("com.github.cc11001100.weavergirl.api.plugin.AbstractPlugin"));
  }

  @Test
  void theWeaveAnnotationsResolveParentFirst() throws Exception {
    // A second copy would make Class#isAnnotationPresent compare two different types and answer
    // "absent", so annotation scanning would find nothing under the agent.
    assertTrue(parentFirst("com.github.cc11001100.weavergirl.annotation.WeaveClass"));
  }

  /** Each advice-bridge package the inlined advice reads from must be parent-first. */
  @Test
  void theAdviceBridgePackagesResolveParentFirst() throws Exception {
    for (String prefix :
        new String[] {
          "com.github.cc11001100.weavergirl.core.interceptor.",
          "com.github.cc11001100.weavergirl.core.sampling.",
          "com.github.cc11001100.weavergirl.core.status.",
          "com.github.cc11001100.weavergirl.core.switches.",
          "com.github.cc11001100.weavergirl.core.circuit.",
          "com.github.cc11001100.weavergirl.core.introduction."
        }) {
      assertTrue(parentFirst(prefix + "Any"), "bridge package not parent-first: " + prefix);
    }
  }

  /**
   * The management package is split: the metrics cluster AgentMonitor writes to is parent-first by
   * exact name, and the rest (the API server, the pointcut preview) is child-first because it
   * references the isolated engine.
   */
  @Test
  void theManagementMetricsClusterResolvesParentFirstByExactName() throws Exception {
    for (String name :
        new String[] {
          "com.github.cc11001100.weavergirl.core.management.AgentMonitor",
          "com.github.cc11001100.weavergirl.core.management.AgentMXBean",
          "com.github.cc11001100.weavergirl.core.management.StartupMetrics",
          "com.github.cc11001100.weavergirl.core.management.AgentSelfMonitor",
          "com.github.cc11001100.weavergirl.core.management.AgentMonitor$1"
        }) {
      assertTrue(parentFirst(name), "metrics cluster class not parent-first: " + name);
    }
    // A parent-first class may not reference an isolated one; the preview service does, so it
    // must resolve child-first. The whole-package prefix this replaces was caught failing that
    // rule by ParentFirstClosureTest.
    assertFalse(parentFirst("com.github.cc11001100.weavergirl.core.management.PointcutPreviewService"));
    assertFalse(
        parentFirst("com.github.cc11001100.weavergirl.core.management.AgentApiServer"),
        "AgentApiServer references the isolated engine and must resolve child-first");
    assertFalse(parentFirst("com.github.cc11001100.weavergirl.core.management.AgentDiagnostics"));
    // A fake class in the package proves no prefix is left behind.
    assertFalse(parentFirst("com.github.cc11001100.weavergirl.core.management.Unknown"));
  }

  @Test
  void theInterceptorHolderResolvesParentFirst() throws Exception {
    // The single most important one: the advice reads/writes the registry through it.
    assertTrue(parentFirst("com.github.cc11001100.weavergirl.core.InterceptorHolder"));
  }

  /**
   * The classes the parent-first {@code InterceptorHolder} types its hot path on must resolve to ONE
   * Class across the boundary. If they stay child-first the isolated loader defines a second copy,
   * {@code reg instanceof DefaultInterceptorRegistry} answers false, and every intercepted call
   * re-scans the whole registry instead of using the per-generation dispatch cache. The weave engine
   * is here for the other half of the same split: {@code SelfTransformer.wovenClass} on the system
   * loader answered null because the WOVEN_CLASSES map was written only by the isolated copy.
   */
  @Test
  void theRegistryAndWeaveEngineResolveParentFirst() throws Exception {
    for (String name :
        new String[] {
          "com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry",
          "com.github.cc11001100.weavergirl.core.registry.PluginCallStackTracker",
          "com.github.cc11001100.weavergirl.core.registry.CachedInterceptorRegistry",
          "com.github.cc11001100.weavergirl.weave.SelfTransformer",
          "com.github.cc11001100.weavergirl.weave.ClassIdentity",
          "com.github.cc11001100.weavergirl.weave.MethodWeaver"
        }) {
      assertTrue(
          parentFirst(name),
          "must be parent-first so the isolated engine and the parent-first InterceptorHolder share "
              + "one Class: " + name);
    }
    // FieldAdvice sits right beside InterceptorHolder on the field-access path and is the exact-name
    // entry added with it; the rest of the core root package (WeaverGirl, InterceptAdvice) stays
    // child-first.
    assertTrue(parentFirst("com.github.cc11001100.weavergirl.core.FieldAdvice"));
    assertFalse(parentFirst("com.github.cc11001100.weavergirl.core.WeaverGirl"));
    assertFalse(parentFirst("com.github.cc11001100.weavergirl.core.InterceptAdvice"));
    // A fake class in the registry package must also be parent-first (prefix, not exact list).
    assertTrue(parentFirst("com.github.cc11001100.weavergirl.core.registry.Unknown"));
  }

  @Test
  void theJdkResolvesParentFirst() throws Exception {
    assertTrue(parentFirst("java.lang.String"));
    assertTrue(parentFirst("com.sun.net.httpserver.HttpServer"));
  }

  /** The agent body — the transformer, plugin loader, ByteBuddy — must stay child-first. */
  @Test
  void theAgentBodyResolvesChildFirst() throws Exception {
    assertFalse(parentFirst("com.github.cc11001100.weavergirl.core.WeaverGirl"));
    assertFalse(parentFirst("com.github.cc11001100.weavergirl.core.transformer.WeaverTransformer"));
    assertFalse(parentFirst("com.github.cc11001100.weavergirl.core.plugin.PluginLoader"));
    // ByteBuddy is shaded under this prefix in the packaged jar; it must never come from the host.
    assertFalse(parentFirst("shaded.net.bytebuddy.ByteBuddy"));
  }

  /**
   * A parent-first class actually loads from the parent (same Class object), and an agent-body class
   * that the loader cannot find locally falls back to the parent rather than failing.
   */
  @Test
  void aParentFirstClassIsTheSameObjectAsTheParents() throws Exception {
    AgentClassLoader iso = loader();
    Class<?> viaIso = iso.loadClass("com.github.cc11001100.weavergirl.api.interceptor.Interceptor", true);
    Class<?> viaParent =
        AgentClassLoaderTest.class.getClassLoader().loadClass("com.github.cc11001100.weavergirl.api.interceptor.Interceptor");
    assertSame(viaParent, viaIso, "the API class must be one shared Class object");
    assertNotSame(iso, viaIso.getClassLoader(), "the API class must not be defined by the isolated loader");
  }
}
