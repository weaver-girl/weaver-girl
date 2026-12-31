package com.github.cc11001100.weavergirl.core.plugin;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.plugin.WeaverPlugin;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.core.transformer.SelfWeavePlanner;
import com.github.cc11001100.weavergirl.weave.SelfTransformer;
import java.io.File;
import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A plugin that is hot-unloaded must not leave its engine records behind.
 *
 * <p>The engine keys its plan fingerprints, cached plans and woven-class record by (loader, name).
 * Those keys hold their loader weakly, so the entries would fall away once the loader is collected
 * — but an operator unloading a jar expects the state to go at the unload. Left behind, a reload of
 * the same jar would inherit the previous version's fingerprints, and its own classes (defined by
 * a <em>new</em> loader) would compare equal to records made for the old one.
 *
 * <p>This drives the real path: a plugin jar is scanned and loaded, a class the jar defines is
 * woven through {@link SelfWeavePlanner}, then the jar is removed and the loader unloads it.
 */
class PluginUnloadForgetsEngineStateTest {

  private static final String PLUGIN_CLASS = "fixture.QuietPlugin";
  private static final String PLUGIN_INTERNAL_NAME = "fixture/QuietPlugin";

  private static Instrumentation instrumentation;

  @BeforeAll
  static void attach() {
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable failure) {
      System.out.println("PLUGIN-UNLOAD-ATTACH-FAILED " + failure);
      instrumentation = null;
    }
    Assumptions.assumeTrue(instrumentation != null, "Byte Buddy attach unavailable");
  }

  @TempDir Path tempDir;

  @Test
  void unloadingAJarDropsThePlanFingerprintAndTheWovenRecordOfItsLoader() throws Exception {
    Path jar = pluginJar("quiet.jar", "quiet");

    DefaultInterceptorRegistry registry = new DefaultInterceptorRegistry();
    // A no-op hook on the plugin's own method: the planner emits a real plan for the class, which
    // is what makes the weave record it under the plugin loader.
    registry.register(
        new InterceptorDefinition(
            "unload-fixture",
            new Pointcut(
                ClassMatcher.byName(PLUGIN_CLASS), MethodMatcher.byName("name")),
            new Interceptor() {},
            0,
            InterceptorDefinition.AdviceMode.STANDARD));

    PluginLoader pluginLoader = new PluginLoader();
    List<WeaverPlugin> loaded =
        pluginLoader.loadPluginsFromDirectory(
            tempDir.toString(), registry, Collections.emptyMap());
    assertEquals(1, loaded.size(), "the fixture jar must load");
    ClassLoader pluginClassLoader = loaded.get(0).getClass().getClassLoader();
    assertNotSame(
        getClass().getClassLoader(),
        pluginClassLoader,
        "the plugin class must come from the jar's own isolated loader");

    SelfTransformer transformer =
        SelfWeavePlanner.install(
            registry, instrumentation, Collections.emptyList(), false, null, null, null);
    try {
      int woven =
          transformer.retransform(
              new Class<?>[] {loaded.get(0).getClass()});
      assertTrue(woven >= 1, "the plugin class must have been woven, got " + woven);
      assertSame(
          loaded.get(0).getClass(),
          SelfTransformer.wovenClass(pluginClassLoader, PLUGIN_INTERNAL_NAME));
      assertTrue(SelfTransformer.isWoven(loaded.get(0).getClass()));
      assertEquals(
          1,
          countSignaturesFor(pluginClassLoader),
          "the plan fingerprint is recorded for the plugin's loader");

      Files.delete(jar);
      List<WeaverPlugin> removed = pluginLoader.unloadMissingJars(tempDir.toString());
      assertFalse(removed.isEmpty(), "removing the jar must unload its plugin");

      assertNull(
          SelfTransformer.wovenClass(pluginClassLoader, PLUGIN_INTERNAL_NAME),
          "the woven-class record of the unloaded loader must be gone");
      assertEquals(
          0,
          countSignaturesFor(pluginClassLoader),
          "the plan fingerprint of the unloaded loader must be gone");
    } finally {
      transformer.uninstall();
    }
  }

  /**
   * How many emitted-plan fingerprints the process still holds for {@code loader}.
   *
   * <p>Read through the planner's published view: it is the same map instance the planner hands
   * the transformer, so a transformer's write shows up here.
   */
  private static int countSignaturesFor(ClassLoader loader) {
    int count = 0;
    for (com.github.cc11001100.weavergirl.weave.ClassIdentity key :
        SelfWeavePlanner.planSignatures().keySet()) {
      if (key.loader() == loader) {
        count++;
      }
    }
    return count;
  }

  private Path pluginJar(String fileName, String pluginName) throws Exception {
    String source =
        "package fixture;\n"
            + "public class QuietPlugin"
            + " implements com.github.cc11001100.weavergirl.api.plugin.WeaverPlugin {\n"
            + "  public String name() { return \""
            + pluginName
            + "\"; }\n"
            + "  public void init(com.github.cc11001100.weavergirl.api.plugin.PluginContext c) {}\n"
            + "  public void registerInterceptors("
            + "com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry r) {}\n"
            + "}\n";

    Path src = Files.createTempDirectory("unload-src");
    Path classes = Files.createTempDirectory("unload-classes");
    try {
      Path javaFile = src.resolve("QuietPlugin.java");
      Files.write(javaFile, source.getBytes(StandardCharsets.UTF_8));
      JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
      StandardJavaFileManager files = compiler.getStandardFileManager(null, null, null);
      try {
        Boolean ok =
            compiler
                .getTask(
                    null,
                    files,
                    null,
                    java.util.Arrays.asList(
                        "-classpath",
                        System.getProperty("java.class.path"),
                        "-d",
                        classes.toString(),
                        "--release",
                        "8"),
                    null,
                    files.getJavaFileObjects(javaFile.toFile()))
                .call();
        assertEquals(Boolean.TRUE, ok, "fixture plugin failed to compile");
      } finally {
        files.close();
      }

      Path jar = tempDir.resolve(fileName);
      try (java.util.jar.JarOutputStream out =
          new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
        java.util.jar.JarEntry entry =
            new java.util.jar.JarEntry("fixture/QuietPlugin.class");
        out.putNextEntry(entry);
        out.write(Files.readAllBytes(classes.resolve("fixture").resolve("QuietPlugin.class")));
        out.closeEntry();
        entry =
            new java.util.jar.JarEntry(
                "META-INF/services/com.github.cc11001100.weavergirl.api.plugin.WeaverPlugin");
        out.putNextEntry(entry);
        out.write(PLUGIN_CLASS.getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
      }
      return jar;
    } finally {
      delete(src.toFile());
      delete(classes.toFile());
    }
  }

  private static void delete(File file) {
    File[] children = file.listFiles();
    if (children != null) {
      for (File child : children) {
        delete(child);
      }
    }
    file.delete();
  }
}
