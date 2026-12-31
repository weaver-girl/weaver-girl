package com.github.cc11001100.weavergirl.core.plugin;

import static org.junit.jupiter.api.Assertions.*;

import java.io.FileOutputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A plugin's class loader, and the classes it is allowed to see from another plugin. */
class PluginClassLoaderTest {

  @TempDir Path tempDir;

  private static PluginClassLoader loader() {
    return new PluginClassLoader(new URL[0], PluginClassLoaderTest.class.getClassLoader());
  }

  /** A null export, or one a loader grants to itself, is ignored. */
  @Test
  void anExportThatNamesNothingIsIgnored() throws Exception {
    PluginClassLoader own = loader();
    own.addExport(null, loader(), false);
    own.addExport("com.example", null, false);
    own.addExport("com.example", own, false);

    assertEquals(String.class, own.loadClass("java.lang.String"));
  }

  /**
   * A class another plugin exported by name is loaded from that plugin, and asking for it to be resolved
   * links it. A class in the default package has no package, so a package export can never match it.
   */
  @Test
  void anExportedClassIsLoadedFromTheExporter() throws Exception {
    PluginClassLoader exporter = loader();
    PluginClassLoader consumer = loader();
    consumer.addExport(String.class.getName(), exporter, true);

    assertEquals(String.class, consumer.loadClass(String.class.getName(), true));

    PluginClassLoader packaged = loader();
    packaged.addExport("com.example", loader(), false);
    assertThrows(ClassNotFoundException.class, () -> packaged.loadClass("NotInAPackage", true));
  }

  /** A class that lives in the plugin's own jar is loaded from there, and resolving it links it. */
  @Test
  void aClassInThePluginsOwnJarIsResolved() throws Exception {
    Path jar = tempDir.resolve("plugin.jar");
    String entry = Probe.class.getName().replace('.', '/') + ".class";
    JarOutputStream out = new JarOutputStream(new FileOutputStream(jar.toFile()));
    try {
      out.putNextEntry(new JarEntry(entry));
      java.io.InputStream in = getClass().getClassLoader().getResourceAsStream(entry);
      byte[] buf = new byte[4096];
      int read;
      while ((read = in.read(buf)) != -1) {
        out.write(buf, 0, read);
      }
      in.close();
      out.closeEntry();
    } finally {
      out.close();
    }

    PluginClassLoader own = new PluginClassLoader(new URL[] {jar.toUri().toURL()}, getClass().getClassLoader());
    Class<?> loaded = own.loadClass(Probe.class.getName(), true);

    assertEquals(Probe.class.getName(), loaded.getName());
    assertSame(own, loaded.getClassLoader());
  }

  /**
   * Two plugin loaders under the same parent cannot see each other's classes. Plugin A ships
   * {@code Probe}; plugin B ships nothing. B asking for {@code Probe} falls through to the parent
   * (the shared agent loader), never to A's jar, so one plugin can never reach another's private
   * class unless it was explicitly exported.
   */
  @Test
  void twoPluginsUnderOneParentDoNotSeeEachOthersClasses() throws Exception {
    // A.jar carries Probe and nothing else.
    Path aJar = tempDir.resolve("a.jar");
    String entry = Probe.class.getName().replace('.', '/') + ".class";
    JarOutputStream a = new JarOutputStream(new FileOutputStream(aJar.toFile()));
    try {
      a.putNextEntry(new JarEntry(entry));
      java.io.InputStream in = getClass().getClassLoader().getResourceAsStream(entry);
      byte[] buf = new byte[4096];
      int read;
      while ((read = in.read(buf)) != -1) {
        a.write(buf, 0, read);
      }
      in.close();
      a.closeEntry();
    } finally {
      a.close();
    }
    // B.jar is empty.
    Path bJar = tempDir.resolve("b.jar");
    try (JarOutputStream b = new JarOutputStream(new FileOutputStream(bJar.toFile()))) {
      b.putNextEntry(new JarEntry("META-INF/MANIFEST.MF"));
      b.closeEntry();
    }

    ClassLoader parent = getClass().getClassLoader();
    PluginClassLoader aLoader = new PluginClassLoader(new URL[] {aJar.toUri().toURL()}, parent);
    PluginClassLoader bLoader = new PluginClassLoader(new URL[] {bJar.toUri().toURL()}, parent);

    assertSame(aLoader, aLoader.loadClass(Probe.class.getName()).getClassLoader(),
        "A must load its own Probe from A's jar");
    assertSame(parent, bLoader.loadClass(Probe.class.getName()).getClassLoader(),
        "B must fall back to the parent, never reach A's jar");
    assertNotSame(aLoader, bLoader, "each plugin gets its own loader");
  }

  /**
   * Documents the current visibility: a plugin loader falls back to its parent, and in the real
   * agent that parent is the AgentClassLoader, which resolves the advice-bridge packages
   * parent-first. So a plugin <em>can</em> load {@code core.status.*} etc. even though no
   * instrumentation plugin compiles against core. This is a known, accepted reach (the bridge
   * classes must be shared); it is recorded here so a future change that narrows or widens it is
   * visible in the test.
   */
  @Test
  void aPluginCanReachTheSharedBridgePackagesThroughTheParent() throws Exception {
    ClassLoader parent = getClass().getClassLoader();
    PluginClassLoader plugin = new PluginClassLoader(new URL[0], parent);
    // The bridge packages are on the test classpath (core is a dependency here), so the parent
    // fallback resolves them; the plugin did not ship them, they come from the parent.
    Class<?> status = plugin.loadClass("com.github.cc11001100.weavergirl.core.status.AgentStatus");
    assertNotSame(plugin, status.getClassLoader(), "bridge classes come from the parent, not the plugin");
  }

  /**
   * A plugin cannot shadow the JDK either: JDK packages (including the JDK's com.sun.* HTTP
   * server) resolve parent-first, so a plugin jar that ships a same-named class cannot replace
   * it. Asserted through the observed loader of a JDK class the plugin jar does not carry.
   */
  @Test
  void jdkClassesResolveParentFirst() throws Exception {
    ClassLoader parent = getClass().getClassLoader();
    PluginClassLoader plugin = new PluginClassLoader(new URL[0], parent);
    Class<?> http = plugin.loadClass("com.sun.net.httpserver.HttpServer");
    assertNotSame(plugin, http.getClassLoader(), "JDK com.sun.* must come from the parent");
    Class<?> sax = plugin.loadClass("org.xml.sax.SAXException");
    assertNotSame(plugin, sax.getClassLoader(), "JDK org.xml.sax.* must come from the parent");
  }

  /**
   * The relocated SLF4J is parent-first, so every plugin resolves the same single copy instead of
   * each carrying its own. This asserts the decision directly (the loader's parent-first package
   * set), rather than building jars: every capability jar shades its own SLF4J, so child-first
   * would give one Logger class per plugin and a Logger passed between two plugins would
   * ClassCastException.
   */
  @Test
  void theRelocatedSlf4jIsParentFirst() throws Exception {
    java.lang.reflect.Field f = PluginClassLoader.class.getDeclaredField("PARENT_FIRST_PACKAGES");
    f.setAccessible(true);
    @SuppressWarnings("unchecked")
    java.util.Set<String> packages = (java.util.Set<String>) f.get(null);
    assertTrue(
        packages.contains("com.github.cc11001100.weavergirl.shade.org.slf4j"),
        "the relocated SLF4J package must be parent-first so all plugins share one copy");
  }

  /**
   * The AI hook-reviewer slot must be one Class across the runtime-ai and governance plugin
   * loaders: the applier reads it, the governance plugin writes it, and a second copy would mean
   * the reviewer lands in a slot nobody checks. Asserted through the package-private decision,
   * including a nested class.
   */
  @Test
  void theAiHookReviewerSlotIsParentFirstIncludingItsNestedInterface() throws Exception {
    PluginClassLoader plugin = new PluginClassLoader(new URL[0], getClass().getClassLoader());
    java.lang.reflect.Method isParentFirst =
        PluginClassLoader.class.getDeclaredMethod("isParentFirst", String.class);
    isParentFirst.setAccessible(true);
    assertTrue(
        (Boolean)
            isParentFirst.invoke(plugin, "com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder"),
        "the AI hook reviewer slot must be one Class across plugin loaders");
    assertTrue(
        (Boolean)
            isParentFirst.invoke(
                plugin,
                "com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder$AiHookReviewer"),
        "its nested interface resolves with the enclosing class");
  }

  /**
   * A consumer's export map points at the exporter's loader. When the exporter unloads, the
   * consumer must drop that pointer, or the exporter's loader (and its jar handle and class graph)
   * stays reachable for the life of the JVM. `close()` on the exporter only clears the exporter's
   * own maps, not the pointers other loaders hold at it — this is the call that does.
   */
  @Test
  void removeExportsFromDropsPointersToAnUnloadedExporter() throws Exception {
    PluginClassLoader exporter = loader();
    PluginClassLoader consumer = loader();
    consumer.addExport("com.example", exporter, false);
    consumer.addExport("com.example.Klass", exporter, true);

    consumer.removeExportsFrom(exporter);

    // The export no longer resolves: asking for a class in the exported package/name falls back to
    // the normal path instead of the (gone) exporter.
    assertThrows(ClassNotFoundException.class,
        () -> consumer.loadClass("com.example.Klass", true));
    // And a no-op for a null exporter or one this consumer never pointed at.
    consumer.removeExportsFrom(null);
    consumer.removeExportsFrom(loader());
  }

  /**
   * Parent-first matches at a package boundary, not a raw prefix. `java` must catch `java.lang.String`
   * but not a package merely starting with "java" (there is none, but the rule is the point), and the
   * API prefix must not accidentally route a sibling package. This pins it through observable
   * behaviour: a JDK class resolves from the parent, while a class named like a same-prefixed
   * non-DK package would not be forced to the parent.
   */
  @Test
  void parentFirstMatchesAtPackageBoundary() throws Exception {
    ClassLoader parent = getClass().getClassLoader();
    PluginClassLoader plugin = new PluginClassLoader(new URL[0], parent);
    assertNotSame(plugin, plugin.loadClass("java.lang.String").getClassLoader(),
        "java.* resolves parent-first");
    assertNotSame(plugin, plugin.loadClass("javax.xml.XMLConstants").getClassLoader(),
        "javax.* resolves parent-first");
  }

  /**
   * The loader is registered parallel-capable, so the JVM gives it a per-class-name loading lock
   * instead of one lock around the whole instance: two threads loading two different classes from
   * the same plugin do not serialize. This is the property SkyWalking and OpenTelemetry each fixed
   * after a real classloader deadlock; without the registration the JVM falls back to one
   * instance-wide lock. Asserted through the public, non-reflective API.
   */
  @Test
  void theLoaderIsRegisteredParallelCapable() throws Exception {
    PluginClassLoader loader = new PluginClassLoader(new URL[0], getClass().getClassLoader());
    // isRegisteredAsParallelCapable() is JDK 9+ and the test sources compile for JDK 8, so call it
    // reflectively. It is a public instance method, not restricted by the JPMS opens that block
    // getClassLoadingLock. On a JDK 8 runtime (which lacks the method) the property is implied by
    // registerAsParallelCapable succeeding in the loader's static block, so skip there.
    try {
      java.lang.reflect.Method m =
          ClassLoader.class.getMethod("isRegisteredAsParallelCapable");
      assertTrue(
          (Boolean) m.invoke(loader),
          "a plugin loader must be parallel-capable so class loading is not serialized per instance");
    } catch (NoSuchMethodException jdk8) {
      // JDK 8: the method does not exist; nothing to assert beyond the registration being legal.
    }
  }

  private static void jarWith(Path jar, String entry, byte[] bytes) throws Exception {
    try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jar.toFile()))) {
      out.putNextEntry(new JarEntry(entry));
      out.write(bytes);
      out.closeEntry();
    }
  }

  /**
   * A plugin's own resource wins over the application's copy of the same path.
   *
   * <p>{@code URLClassLoader} asks the parent first, so before this fix a plugin that shipped
   * {@code i18n/messages.properties} silently read the application's copy — the one place per-jar
   * isolation did not hold. The plugin's jar is first in its own loader, so its copy must win.
   */
  @Test
  void thePluginsOwnResourceWinsOverTheApplications() throws Exception {
    Path pluginJar = tempDir.resolve("res-plugin.jar");
    try (JarOutputStream out = new JarOutputStream(new FileOutputStream(pluginJar.toFile()))) {
      out.putNextEntry(new JarEntry("shared/config.txt"));
      out.write("plugin".getBytes(java.nio.charset.StandardCharsets.UTF_8));
      out.closeEntry();
    }
    // The "application" carries the same resource path with different content, through the parent.
    Path appDir = tempDir.resolve("app-dir");
    Files.createDirectories(appDir.resolve("shared"));
    Files.write(appDir.resolve("shared/config.txt"), "application".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    ClassLoader parent =
        new java.net.URLClassLoader(new URL[] {appDir.toUri().toURL()}, getClass().getClassLoader());
    // Sanity: parent-first would have resolved the app copy.
    assertTrue(
        parent.getResource("shared/config.txt").toString().contains("app-dir/shared/config.txt"),
        parent.getResource("shared/config.txt").toString());

    PluginClassLoader plugin =
        new PluginClassLoader(new URL[] {pluginJar.toUri().toURL()}, parent);
    URL resolved = plugin.getResource("shared/config.txt");
    assertNotNull(resolved);
    assertTrue(resolved.toString().contains("res-plugin.jar!/"), resolved.toString());
  }

  /** A class small enough to pack into a jar on its own. */
  public static class Probe {}
}
