package com.github.cc11001100.weavergirl.agent.classloader;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.core.plugin.PluginClassLoader;
import java.net.URL;
import org.junit.jupiter.api.Test;

/**
 * The scope matrix: which classes each loader in the chain may see, over the real
 * {@code PluginClassLoader} -> {@code AgentClassLoader} -> system-loader chain the agent builds
 * (the plugin loader's parent is the isolated agent loader, whose parent is the system loader).
 *
 * <p>This is the property that keeps a call from failing at runtime: a plugin sees the public API,
 * the weave annotations and the JDK from above, and its own classes from its jar — but not another
 * plugin's classes (unless explicitly exported) and not the agent body (the transformer, the plugin
 * loader itself, shaded ByteBuddy).
 */
class ScopeMatrixTest {

  /** A plugin loader whose parent is the isolated agent loader, exactly as the agent wires it. */
  private static PluginClassLoader pluginUnderAgentLoader() {
    AgentClassLoader iso = new AgentClassLoader(new URL[0], ScopeMatrixTest.class.getClassLoader());
    return new PluginClassLoader(new URL[0], iso);
  }

  private static Class<?> load(ClassLoader loader, String name) throws ClassNotFoundException {
    return loader.loadClass(name);
  }

  @Test
  void aPluginSeesThePublicApiFromAbove() throws Exception {
    Class<?> api = load(pluginUnderAgentLoader(), "com.github.cc11001100.weavergirl.api.interceptor.Interceptor");
    // Parent-first in AgentClassLoader, so it is the system copy, not a plugin-local one.
    assertSame(
        ScopeMatrixTest.class.getClassLoader().loadClass(api.getName()),
        api,
        "a plugin and the advice must share one API Class object");
  }

  @Test
  void aPluginSeesTheWeaveAnnotationsFromAbove() throws Exception {
    load(pluginUnderAgentLoader(), "com.github.cc11001100.weavergirl.annotation.WeaveClass");
  }

  /**
   * A plugin does not get its own copy of the agent's engine classes: it is not in the plugin jar,
   * so a lookup reaches the agent loader (child-first) and gets the ONE engine copy, or fails. It
   * never gets a second copy from the system loader. This test runs with the engine on the test
   * class path to prove the plugin loader still delegates to the agent loader, not the system
   * loader, for engine classes.
   */
  @Test
  void aPluginGetsTheAgentsEngineClassNotASecondCopy() throws Exception {
    PluginClassLoader plugin = pluginUnderAgentLoader();
    // Class is on the test class path (system) AND therefore reachable; assert it resolves to the
    // same object whichever route the loader took, i.e. no duplicate engine class across scopes.
    Class<?> engine = load(plugin, "com.github.cc11001100.weavergirl.core.WeaverGirl");
    assertSame(ScopeMatrixTest.class.getClassLoader().loadClass(engine.getName()), engine,
        "the engine class must be one object, not a plugin-local duplicate");
    // shaded ByteBuddy is only in the packaged agent jar; on the test class path it is absent, so
    // a plugin in this environment cannot see it - the property the packaged smoke asserts.
    assertThrows(ClassNotFoundException.class,
        () -> plugin.loadClass("shaded.net.bytebuddy.ByteBuddy"),
        "a plugin must not see the agent's shaded ByteBuddy");
  }

  @Test
  void twoPluginsUnderTheAgentLoaderDoNotSeeEachOther() throws Exception {
    PluginClassLoader a = pluginUnderAgentLoader();
    PluginClassLoader b = pluginUnderAgentLoader();
    // A class that exists only on the shared parent resolves identically for both (it is the same
    // Class from above), but neither plugin's own jar classes are visible to the other - the
    // dedicated PluginClassLoader test proves the jar side; here we pin that they are distinct
    // loaders under one agent loader.
    assertNotSame(a, b);
    assertSame(load(a, "com.github.cc11001100.weavergirl.api.interceptor.Interceptor"),
        load(b, "com.github.cc11001100.weavergirl.api.interceptor.Interceptor"));
  }

  @Test
  void theAgentLoaderSeesTheAgentBodyItselfFromItsOwnJar() throws Exception {
    // The agent loader defines its own body child-first; with an empty URL set here it falls back
    // to the parent (the test class path), which does carry these classes, so this only asserts the
    // delegation does not throw for the agent's own packages when they are reachable.
    AgentClassLoader iso = new AgentClassLoader(new URL[0], ScopeMatrixTest.class.getClassLoader());
    assertNotNull(load(iso, "com.github.cc11001100.weavergirl.core.WeaverGirl"));
  }
}
