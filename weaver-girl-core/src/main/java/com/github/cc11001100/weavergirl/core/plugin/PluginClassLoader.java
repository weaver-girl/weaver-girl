package com.github.cc11001100.weavergirl.core.plugin;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Child-first (parent-last) ClassLoader for plugin isolation. Each plugin JAR gets its own
 * PluginClassLoader instance.
 *
 * <p>Loading order:
 *
 * <ol>
 *   <li>Check if the class belongs to a parent-first package (agent API, JDK) — delegate to parent
 *   <li>Try to load from the plugin JAR first (child-first)
 *   <li>Fall back to parent ClassLoader if not found
 * </ol>
 *
 * <p>This prevents plugin-to-plugin coupling and supports the "drop-in JAR" deployment model.
 * Plugins cannot see each other's classes but can see agent-core classes (via parent delegation).
 *
 * <p>Security: Agent API and JDK packages are always loaded parent-first to prevent a malicious
 * plugin from spoofing agent framework classes.
 */
public class PluginClassLoader extends URLClassLoader {

  /**
   * Packages that must always be loaded by the parent (agent) ClassLoader. This prevents plugins
   * from overriding agent API classes or JDK classes (class spoofing attack).
   */
  private static final Set<String> PARENT_FIRST_PACKAGES;

  static {
    // Register as parallel-capable so the JVM uses a per-class-name lock (getClassLoadingLock)
    // rather than a lock around the whole loader instance. Without this, two threads loading
    // different classes from the same plugin serialize, and a child-first chain (plugin -> agent
    // loader) that locks instance-to-instance can deadlock -- the failure SkyWalking and
    // OpenTelemetry both hit and fixed by registering here.
    ClassLoader.registerAsParallelCapable();
    Set<String> set = new HashSet<>();
    set.add("com.github.cc11001100.weavergirl.api");
    set.add("com.github.cc11001100.weavergirl.annotation");
    // The relocated SLF4J facade. Every capability jar shades its own copy, so if each plugin
    // loaded it child-first there would be one SLF4J class set per plugin (126 of them in a
    // full distribution) and any Logger/handler passed between plugins would ClassCastException.
    // Parent-first makes all plugins share the one AgentClassLoader copy, which itself resolves
    // parent-first (see AgentClassLoader) so it is the same set as the engine and the bridge.
    set.add("com.github.cc11001100.weavergirl.shade.org.slf4j");
    set.add("java");
    set.add("javax");
    set.add("sun");
    set.add("jdk");
    set.add("org.w3c.dom");
    set.add("org.xml.sax");
    set.add("org.ietf.jgss");
    set.add("org.omg");
    // The JDK's own com.sun.net.httpserver etc.: a plugin must not shadow these either.
    set.add("com.sun");
    PARENT_FIRST_PACKAGES = Collections.unmodifiableSet(set);
    // The AI hook-reviewer slot must be one Class across every plugin loader: the runtime-ai
    // applier and the governance plugin that installs a reviewer are separate capability jars,
    // and a second copy of the holder would mean the reviewer registers into a slot the applier
    // never reads. The package it lives in (core.ai) shares its parent with core.transformer,
    // which stays child-first, so this one class is listed individually.
    java.util.Set<String> exact = new java.util.HashSet<>();
    exact.add("com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder");
    PARENT_FIRST_CLASSES = Collections.unmodifiableSet(exact);
  }

  /** Exact class names (and their nested classes) resolved parent-first; see the static block. */
  private static final java.util.Set<String> PARENT_FIRST_CLASSES;

  public PluginClassLoader(URL[] urls, ClassLoader parent) {
    super(urls, parent);
  }

  /**
   * What another plugin exports, loaded by that plugin's class loader. A plugin that depends on the exporter
   * can see exactly these classes and no others the exporter defines, so one plugin can publish a service
   * interface another consumes without it having to live in the shared API.
   *
   * <p>An entry is either a package or one class. A package exposes every class directly in it and nothing in
   * a subpackage; a class exposes that one class, so an implementation that sits next to an exported interface
   * stays hidden.
   */
  private final java.util.concurrent.ConcurrentHashMap<String, PluginClassLoader> exportedPackages =
      new java.util.concurrent.ConcurrentHashMap<>();

  private final java.util.concurrent.ConcurrentHashMap<String, PluginClassLoader> exportedClasses =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * See {@code name} through {@code exporter}. {@code className} says which it is, because a package and a class
   * are written the same way: {@code com.example.clock} is the package, {@code com.example.clock.Clock} is the
   * one class. A package is matched exactly, so a class in a subpackage the exporter did not name stays hidden,
   * and a class export exposes that one class and not the one sitting next to it.
   */
  public void addExport(String name, PluginClassLoader exporter, boolean className) {
    if (name == null || exporter == null || exporter == this) {
      return;
    }
    (className ? exportedClasses : exportedPackages).put(name, exporter);
  }

  /**
   * The class loader a plugin exported {@code className} through, or {@code null}. A class named on its own
   * wins over the package it sits in, so a plugin can export one class of a package and keep the rest.
   */
  private PluginClassLoader exporterOf(String className) {
    PluginClassLoader named = exportedClasses.get(className);
    if (named != null) {
      return named;
    }
    int dot = className.lastIndexOf('.');
    if (dot < 0) {
      return null;
    }
    return exportedPackages.get(className.substring(0, dot));
  }

  /**
   * Close this loader and drop every cross-plugin reference it holds.
   *
   * <p>A class loader is only garbage once nothing can reach it: while an unloading plugin's loader is
   * still named in a sibling's export map, the whole class graph — and the jar handle behind it — stays
   * alive. Clearing the maps here is what lets the JVM collect it after the plugin is destroyed.
   *
   * <p>Closing twice is safe. Classes already loaded keep working, but anything the plugin wove into
   * application classes has to stop resolving first (the registry and interceptor cleanup run before
   * this call).
   */
  @Override
  public void close() throws java.io.IOException {
    exportedPackages.clear();
    exportedClasses.clear();
    super.close();
  }

  /**
   * Drop every export entry in this loader that points at {@code exporter}. Called by the plugin
   * loader on the surviving plugins when a plugin is unloaded: a consumer's export map is one of the
   * references that keep an unloaded plugin's loader (and its jar handle and whole class graph)
   * reachable. {@link #close()} only clears the maps of the loader being closed, not the pointers
   * other loaders hold at it.
   *
   * @param exporter the loader being unloaded (or {@code null}, a no-op)
   */
  public void removeExportsFrom(PluginClassLoader exporter) {
    if (exporter == null) {
      return;
    }
    exportedPackages.values().removeIf(e -> e == exporter);
    exportedClasses.values().removeIf(e -> e == exporter);
  }

  /**
   * Whether {@code name} is one a plugin must resolve from above (the API, the weave annotations,
   * the JDK, the relocated SLF4J) rather than from its own jar. The match is by package boundary:
   * the prefix alone would also catch a differently named package that happens to share a prefix
   * (e.g. {@code ...apiX}), which would be routed to the parent by accident.
   */
  private boolean isParentFirst(String name) {
    if (PARENT_FIRST_CLASSES.contains(name)) {
      return true;
    }
    // A nested class resolves with its enclosing class, e.g. AiHookReviewerHolder$AiHookReviewer.
    int dollar = name.indexOf('$');
    if (dollar > 0 && PARENT_FIRST_CLASSES.contains(name.substring(0, dollar))) {
      return true;
    }
    for (String prefix : PARENT_FIRST_PACKAGES) {
      if (name.equals(prefix) || name.startsWith(prefix + ".")) {
        return true;
      }
    }
    return false;
  }

  /**
   * Look a resource up child-first, the way the class loader looks classes up.
   *
   * <p>{@link URLClassLoader#getResource(String)} always asks the parent first, so a plugin that
   * ships {@code i18n/messages.properties}, a rule file or a template silently read the
   * <em>application's</em> copy of the same path — the one case where per-jar isolation did not
   * hold. Resources in the parent-first packages keep their parent-first lookup, because those are
   * shared on purpose (the API's own bundles).
   */
  @Override
  public java.net.URL getResource(String name) {
    if (name == null || isParentFirst(resourceToClassName(name))) {
      return super.getResource(name);
    }
    java.net.URL own = findResource(name);
    return own != null ? own : super.getResource(name);
  }

  /**
   * Every match, own jar first. {@code getResources} is what a service loader or a template engine
   * iterates, and parent-first there would hide the plugin's own copies behind the application's.
   */
  @Override
  public java.util.Enumeration<java.net.URL> getResources(String name) throws java.io.IOException {
    if (name == null || isParentFirst(resourceToClassName(name))) {
      return super.getResources(name);
    }
    java.util.List<java.net.URL> all = new java.util.ArrayList<>();
    java.util.Enumeration<java.net.URL> own = findResources(name);
    while (own.hasMoreElements()) {
      all.add(own.nextElement());
    }
    java.util.Enumeration<java.net.URL> parent = getParent() == null
        ? java.util.Collections.<java.net.URL>emptyEnumeration()
        : getParent().getResources(name);
    while (parent.hasMoreElements()) {
      java.net.URL url = parent.nextElement();
      if (!all.contains(url)) {
        all.add(url);
      }
    }
    return java.util.Collections.enumeration(all);
  }

  /**
   * The class name a resource path would belong to, for the parent-first decision, or a name no
   * prefix matches when the path is not a class file ({@code i18n/messages.properties}).
   */
  private static String resourceToClassName(String resource) {
    if (!resource.endsWith(".class")) {
      return "";
    }
    String path = resource.substring(0, resource.length() - ".class".length());
    // Only the class name the JVM loads matters; a path prefix is enough to decide parent-first,
    // and a '_' -> '$' rewrite would need the binary-name rule, which a path cannot supply.
    return path.replace('/', '.');
  }

  @Override
  protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
    // Per-class-name lock (requires registerAsParallelCapable above): two threads loading
    // different classes from this same plugin loader no longer serialize, and a recursive
    // parent/child lookup across loaders cannot deadlock on one instance monitor. getClassLoadingLock
    // exists on Java 7+ (it predates the Java 9 change), so this is still Java 8 compatible.
    synchronized (getClassLoadingLock(name)) {
      // 1. Parent-first for agent API and JDK classes, matched at a package boundary.
      if (isParentFirst(name)) {
        return super.loadClass(name, resolve);
      }

      // 2. Check if already loaded
      Class<?> loaded = findLoadedClass(name);
      if (loaded != null) {
        return loaded;
      }

      // 3. A package another plugin exported. It is asked before this jar, so a plugin cannot shadow a
      // class it consumes by shipping one of the same name.
      PluginClassLoader exporter = exporterOf(name);
      if (exporter != null) {
        Class<?> exported = exporter.loadClass(name);
        if (resolve) {
          resolveClass(exported);
        }
        return exported;
      }

      // 4. Try child-first (load from plugin JAR and its dependencies)
      try {
        Class<?> clazz = findClass(name);
        if (resolve) {
          resolveClass(clazz);
        }
        return clazz;
      } catch (ClassNotFoundException e) {
        // 5. Fall back to parent
        return super.loadClass(name, resolve);
      }
    }
  }
}
