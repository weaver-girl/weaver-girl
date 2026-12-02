package com.github.cc11001100.weavergirl.agent;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The agent loader never receives a plugin jar.
 *
 * <p>Every directory — the shipped {@code plugins/} beside the agent jar, and one an operator names
 * with {@code plugins=<dir>} — is loaded only by {@code PluginLoader.loadPluginsFromDirectory}, one
 * class loader per jar. Preloading a directory onto the agent loader as well loaded each plugin
 * twice (two {@code init()} calls, two registered copies of every interceptor, doubled shutdown
 * work); this test pins that the preload list stays empty.
 */
class PluginJarSelectionTest {

  @Test
  void noJarIsEverPreloadedOntoTheAgentLoader() {
    assertTrue(
        WeaverGirlAgent.agentLoaderPluginJars(WeaverGirlAgent.class).isEmpty(),
        "the agent loader must never carry a plugin jar; loadPluginsFromDirectory is the only path");
  }
}
