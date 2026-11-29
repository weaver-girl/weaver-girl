package com.github.cc11001100.weavergirl.agent;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

/**
 * Which loader owns the shipped {@code plugins/} directory.
 *
 * <p>The default deployment has no {@code plugins=<dir>} argument; {@code resolveLaunchConfig}
 * injects the shipped directory there, and this decision must send it to the isolated per-jar
 * {@code PluginClassLoader} rather than preloading every jar onto the shared agent loader. Only a
 * directory the operator points at explicitly somewhere else is preloaded.
 */
class PluginJarSelectionTest {

  @TempDir Path root;

  private File shipped() {
    return root.resolve("plugins").toFile();
  }

  @Test
  void nothingConfiguredMeansTheShippedDirectoryIsIsolated() {
    assertTrue(WeaverGirlAgent.isShippedDirectory(null, shipped()));
    assertTrue(WeaverGirlAgent.isShippedDirectory("", shipped()));
    assertTrue(WeaverGirlAgent.isShippedDirectory("   ", shipped()));
  }

  @Test
  void configuringTheShippedDirectoryKeepsItIsolated() {
    assertTrue(WeaverGirlAgent.isShippedDirectory(shipped().getAbsolutePath(), shipped()));
  }

  @Test
  void aDifferentDirectoryIsNotTheShippedOne() {
    assertFalse(
        WeaverGirlAgent.isShippedDirectory(
            root.resolve("somewhere-else").toFile().getAbsolutePath(), shipped()));
  }
}
