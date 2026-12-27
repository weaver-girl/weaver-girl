package com.github.cc11001100.weavergirl.agent.classloader;

import java.net.URL;
import java.net.URLClassLoader;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Child-first (parent-last) ClassLoader that isolates the agent body — most importantly ByteBuddy
 * and the agent's own internals — from the host application's system ClassLoader.
 *
 * <h2>Why this exists</h2>
 *
 * Without an isolated loader, every class in the packaged agent jar lands on the JVM's system
 * ClassLoader (that is how {@code -javaagent} works). An APM/IAST hook base deployed into arbitrary
 * apps will then collide with the host's own ByteBuddy / library versions: first-definer wins, and
 * a version mismatch produces {@link LinkageError} at the host's own expense. Running the agent
 * body in this child-first loader means the agent resolves <em>its</em> ByteBuddy (and its
 * internals) from the agent jar, regardless of what the host carries.
 *
 * <h2>The advice-bridge constraint</h2>
 *
 * ByteBuddy {@code @Advice} is <em>inlined</em>: the advice method's bytecode is copied into each
 * instrumented target, where it then executes on whatever ClassLoader loaded the target. The advice
 * references a small set of "bridge" classes (the interceptor holder, status, sampling, etc.).
 * Those references must resolve to the <strong>same</strong> Class objects that the agent wrote the
 * interceptor registry into — otherwise the advice silently reads a {@code null} registry and
 * interception stops working with no error.
 *
 * <p>To guarantee that, the bridge classes are loaded <strong>parent-first</strong> (i.e. by the
 * system loader, exactly as before isolation). Everything else — ByteBuddy, the transformer, plugin
 * loader, config, metrics, the agent's own entry point — is loaded child-first from the agent jar.
 * The bridge closure is kept closed (bridge classes only reference one another, the JDK, and the
 * public API), so there are no downward references that would break loading.
 *
 * <h2>Loading order</h2>
 *
 * <ol>
 *   <li>Already loaded? return it.
 *   <li>Bridge / API / JDK / relocated-logging package? delegate to parent first.
 *   <li>Otherwise load child-first from the agent jar.
 *   <li>Not found locally? fall back to the parent loader.
 * </ol>
 *
 * <p>This mirrors {@link com.github.cc11001100.weavergirl.core.plugin.PluginClassLoader}'s approach
 * (parent-first security packages, child-first everything else) but with a larger parent-first set
 * that covers the advice bridge. It is Java-8 compatible.
 */
public final class AgentClassLoader extends URLClassLoader {

  static {
    // Register as parallel-capable so fine-grained locking is possible on Java 7+.
    // (isRegisteredAsParallelCapable() is true after this returns true.)
    boolean registered = registerAsParallelCapable();
    assert registered : "AgentClassLoader must register as parallel-capable";
  }

  /**
   * Package prefixes always delegated to the parent (system) loader FIRST.
   *
   * <ul>
   *   <li>JDK packages — always parent-first.
   *   <li>{@code com.sun.} — the JDK's own {@code com.sun.net.httpserver} used by the agent's
   *       health/metrics HTTP servers.
   *   <li>Relocated SLF4J ({@code ...shade.org.slf4j}) — used by the bridge classes, so kept on the
   *       system loader to avoid a split binding. It is namespaced, so it still never clashes with
   *       the host's own {@code org.slf4j}.
   *   <li>{@code ...api.} — the public API. Referenced by the inlined advice AND by plugins; must
   *       be one shared set of Class objects across the isolated and system loaders.
   *   <li>The advice-bridge packages — classes the inlined {@code InterceptAdvice} references at
   *       runtime. Parent-first so {@code setRegistry} (isolated) and the advice (target loader →
   *       system) share one instance.
   * </ul>
   */
  private static final Set<String> PARENT_FIRST_PREFIXES;

  static {
    Set<String> set =
        new HashSet<>(
            Arrays.asList(
                // JDK
                "java.",
                "javax.",
                "sun.",
                "jdk.",
                "org.w3c.dom.",
                "org.xml.sax.",
                "org.ietf.jgss.",
                "org.omg.",
                // JDK HTTP server used by the agent's health/metrics endpoints
                "com.sun.",
                // Relocated logging facade (namespaced — still isolated from host)
                "com.github.cc11001100.weavergirl.shade.org.slf4j.",
                // Public API — shared across the isolated/system boundary
                "com.github.cc11001100.weavergirl.api.",
                // Weave annotations — an application's @WeaveClass classes are loaded by the
                // application loader and reflect on these annotation types. Letting the isolated
                // loader define its own copy makes Class#isAnnotationPresent compare two different
                // types and answer "absent", so annotation scanning found nothing whenever it ran
                // under the agent. Parent-first keeps one copy on the system loader, which is also
                // what the application class path resolves when it carries weaver-girl-annotation.
                "com.github.cc11001100.weavergirl.annotation.",
                // Advice-bridge packages (closed set: only reference each other + API + JDK)
                "com.github.cc11001100.weavergirl.core.interceptor.",
                "com.github.cc11001100.weavergirl.core.sampling.",
                "com.github.cc11001100.weavergirl.core.status.",
                "com.github.cc11001100.weavergirl.core.switches.",
                "com.github.cc11001100.weavergirl.core.circuit.",
                // The introduction delegate/store is inlined into the application's class, so it
                // resolves through the application loader. The engine registers delegates in the
                // isolated loader's copy; without parent-first there would be two stores and the
                // woven method would find no delegate.
                "com.github.cc11001100.weavergirl.core.introduction.",
                // core.management is NOT a prefix: the InterceptorHolder cluster needs exactly
                // AgentMonitor and what it composes from, and the rest of the package (the API
                // server, the pointcut preview) references the ISOLATED engine
                // (SelfWeavePlanner / MethodWeaver / DefaultInterceptorRegistry). A parent-first
                // class may only reference parent-first classes, so those four are listed by name
                // in PARENT_FIRST_CLASSES below and everything else in the package stays
                // child-first. (The whole package was a prefix until the pointcut preview put an
                // isolated-engine reference inside it, which ParentFirstClosureTest caught.)
                // Automatic MDC bridge referenced by the inlined InterceptAdvice. Its state (the
                // MDC-availability verdict) lives in api.context.MdcAvailability (parent-first),
                // so one copy here is correct.
                "com.github.cc11001100.weavergirl.core.context.",
                // Parent-first classes that reference these packages: AgentApiServer (management)
                // calls TopologyJsonExporter.export and JsonEventListener.render, and SamplingMonitor
                // (sampling) calls GracefulDegradationManager.updateSamplingPressure. All three
                // packages reference only the API and the other parent-first packages, so putting
                // them here keeps their static state single. (A parent-first class referencing an
                // isolated one would fail to load on the system loader.)
                "com.github.cc11001100.weavergirl.core.graceful.",
                "com.github.cc11001100.weavergirl.core.topology.",
                "com.github.cc11001100.weavergirl.core.event.",
                // The weave engine (SelfTransformer / MethodWeaver / ClassIdentity) is a closed
                // set: it references only the API, the weave annotations, the JDK and ASM. The
                // parent-first InterceptorHolder reads the woven-class record through
                // SelfTransformer.wovenClass to resolve a class from its name. While the weave
                // package stayed child-first, Holder (on the system loader) resolved a SECOND copy
                // of SelfTransformer, whose WOVEN_CLASSES map was never written by the isolated
                // transformer — so the "class for a woven name" lookup answered null on the
                // diagnostic and name-only paths. Publishing the engine parent-first gives Holder
                // and the isolated transformer one SelfTransformer. Verified under the packaged
                // agent jar with a real -javaagent: before the change the registry Class Holder
                // saw via instanceof was a distinct copy (instanceof == false); after, it is the
                // same Class (instanceof == true). The introduction delegate is a String constant
                // here (IntroductionWeaver.DELEGATE_HOLDER), never a Class reference, so no cycle.
                "com.github.cc11001100.weavergirl.weave.",
                // The registry the parent-first InterceptorHolder instanceofs against.
                // DefaultInterceptorRegistry, PluginCallStackTracker and CachedInterceptorRegistry
                // form a closed set (they reference only one another and the API). Parent-first
                // keeps ONE registry Class across the boundary, so the isolated engine's
                // setRegistry instance is the very type the hot-path dispatch() checks and the
                // per-generation dispatch cache is actually used. Measured under the packaged jar
                // (real -javaagent): before, reg instanceof DefaultInterceptorRegistry answered
                // false, so every intercepted call took the fallback path that re-scans the whole
                // registry (and reflects for a superclass/annotation clause) instead of the
                // generation cache; after, the instanceof answers true. The bySuperClass advice
                // fired either way, so this was a hot-path cost and a split-static-state problem,
                // not a silent functional loss.
                "com.github.cc11001100.weavergirl.core.registry."));
    PARENT_FIRST_PREFIXES = Collections.unmodifiableSet(set);
  }

  /**
   * Specific fully-qualified bridge classes that live in the {@code core} root package. The root
   * package also holds {@code WeaverGirl} and {@code InterceptAdvice}, which must stay isolated, so
   * the whole package cannot be parent-first — we list the bridge members individually.
   */
  /**
   * Exact class names and their nested classes (by {@code Name$} prefix) that must be parent-first
   * but live in the {@code core} root package, which also holds {@code WeaverGirl} and the advice
   * classes themselves and must stay isolated.
   */
  private static final Set<String> PARENT_FIRST_CLASSES;

  static {
    Set<String> set = new HashSet<>();
    // The advice reads/writes the registry and switches through InterceptorHolder (and its nested
    // DispatchView, which the enter/exit advice passes between callbacks), so it MUST resolve to the
    // system-loaded instance setRegistry targeted.
    set.add("com.github.cc11001100.weavergirl.core.InterceptorHolder");
    // pertarget/perthis state: the advice stores a per-instance context here. A second copy on the
    // application loader would hold different entries, so the binding would silently vanish.
    set.add("com.github.cc11001100.weavergirl.core.PerInstanceStore");
    // The instruction-level landing points. The engine weaves an invokestatic whose owner is one of
    // these, and that call resolves through the APPLICATION loader — while a plugin registers its
    // probe through the isolated loader's copy. Two copies means the plugin's registration lands in
    // an array the woven call never reads, and the probe silently receives nothing. They live in
    // core.transformer, which also holds the planner classes and must stay isolated, so each is
    // listed individually rather than by package prefix.
    set.add("com.github.cc11001100.weavergirl.core.transformer.InstructionProbeHooks");
    set.add("com.github.cc11001100.weavergirl.core.transformer.SinkSensorHooks");
    set.add("com.github.cc11001100.weavergirl.core.transformer.ClassDependencyHooks");
    set.add("com.github.cc11001100.weavergirl.core.transformer.FieldAccessHooks");
    // The AI hook-reviewer slot the runtime-ai applier reads and a governance plugin writes. The
    // applier runs on the isolated loader; the reviewer is installed by a capability plugin through
    // the agent's own default context (which loads `core` from this isolated loader). Both ends
    // must see one instance, so the slot is parent-first like the other landing points.
    set.add("com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder");
    // The JMX/spin-up metrics cluster the parent-first InterceptorHolder writes to. The advice's
    // counter bump (InterceptorHolder.incrementInterceptorInvocationCount) and the exit timing
    // (recordInterceptTime) reach AgentMonitor, and the operator reads the same instance through
    // the runtime-jmx plugin. Two copies would count into one and report the other, so the cluster
    // is parent-first — by exact name, because the rest of core.management must stay isolated:
    // AgentApiServer and PointcutPreviewService reference the isolated engine (SelfWeavePlanner,
    // MethodWeaver, DefaultInterceptorRegistry), and a parent-first class may not reference an
    // isolated one. This cluster is a closed set: it references only the JDK, the API, and the
    // relocated slf4j.
    set.add("com.github.cc11001100.weavergirl.core.management.AgentMonitor");
    set.add("com.github.cc11001100.weavergirl.core.management.AgentMXBean");
    set.add("com.github.cc11001100.weavergirl.core.management.StartupMetrics");
    set.add("com.github.cc11001100.weavergirl.core.management.AgentSelfMonitor");
    // FieldAdvice is the field-access dispatch pair the instruction-level FieldAccessHooks calls,
    // and it is inlined-adjacent to InterceptorHolder: it references only the API, InterceptorHolder
    // and the already-parent-first core.interceptor/sampling/status packages. Parent-first so the
    // woven field path and the isolated engine share one FieldAdvice (a second copy would hold its
    // own empty per-instance caches).
    set.add("com.github.cc11001100.weavergirl.core.FieldAdvice");
    PARENT_FIRST_CLASSES = Collections.unmodifiableSet(set);
  }

  public AgentClassLoader(URL[] urls, ClassLoader parent) {
    super(urls, parent);
  }

  /**
   * Build an isolated loader over the jar that defines {@code anchor} (the agent entry class), with
   * the system ClassLoader as parent.
   *
   * @param anchor a class packaged inside the agent jar
   * @return a new isolated agent ClassLoader
   */
  public static AgentClassLoader create(Class<?> anchor) {
    URL[] urls = agentUrls(anchor);
    ClassLoader parent = ClassLoader.getSystemClassLoader();
    return new AgentClassLoader(urls, parent);
  }

  /**
   * Build an isolated loader over the agent jar plus the capability jars that should actually be
   * active. A capability whose jar is not listed here is never loaded — its classes are simply not
   * on the loader.
   *
   * @param anchor a class packaged inside the agent jar
   * @param pluginJars the enabled capability jars, already filtered by configuration
   * @return a new isolated agent ClassLoader
   */
  public static AgentClassLoader create(Class<?> anchor, java.util.List<java.io.File> pluginJars) {
    URL[] base = agentUrls(anchor);
    java.util.List<URL> urls = new java.util.ArrayList<>();
    java.util.Collections.addAll(urls, base);
    if (pluginJars != null) {
      for (java.io.File jar : pluginJars) {
        try {
          urls.add(jar.toURI().toURL());
        } catch (java.net.MalformedURLException e) {
          throw new IllegalStateException("Cannot load capability jar " + jar, e);
        }
      }
    }
    return new AgentClassLoader(urls.toArray(new URL[0]), ClassLoader.getSystemClassLoader());
  }

  /** Resolve the agent jar URL from a class packaged inside it. */
  private static URL[] agentUrls(Class<?> anchor) {
    ProtectionDomain pd = anchor.getProtectionDomain();
    CodeSource cs = pd != null ? pd.getCodeSource() : null;
    URL url = cs != null ? cs.getLocation() : null;
    if (url == null) {
      throw new IllegalStateException(
          "Could not determine agent jar location from "
              + anchor.getName()
              + " (no ProtectionDomain/CodeSource) — cannot build isolated loader");
    }
    return new URL[] {url};
  }

  @Override
  protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
    // Per-class-name lock (registered parallel-capable in the static block). A plain
    // synchronized(this) serializes every distinct class load on one monitor and can deadlock
    // against the child PluginClassLoader during a cross-loader chain. getClassLoadingLock exists
    // on Java 7+, so this is still Java 8 compatible.
    synchronized (getClassLoadingLock(name)) {
      Class<?> c = findLoadedClass(name);
      if (c == null) {
        if (isParentFirst(name)) {
          try {
            c = super.loadClass(name, false);
          } catch (ClassNotFoundException ignored) {
            c = null; // fall through to child-first
          }
        }
        if (c == null) {
          try {
            c = findClass(name);
          } catch (ClassNotFoundException ignored) {
            c = null; // fall through to parent fallback
          }
        }
        if (c == null) {
          c = super.loadClass(name, false);
        }
      }
      if (resolve) {
        resolveClass(c);
      }
      return c;
    }
  }

  /**
   * Whether {@code name} is resolved parent-first (system loader) rather than child-first (the
   * isolated agent jar). Package-visible so the isolation-contract test can assert the decision
   * for a class name without loading it.
   *
   * @param name a fully-qualified class name
   * @return true when the class resolves from the parent loader
   */
  /** The parent-first package prefixes, for the closure test. */
  static java.util.Set<String> parentFirstPrefixes() {
    return PARENT_FIRST_PREFIXES;
  }

  /** The parent-first exact class names, for the closure test. */
  static java.util.Set<String> parentFirstClasses() {
    return PARENT_FIRST_CLASSES;
  }

  static boolean isParentFirst(String name) {
    if (PARENT_FIRST_CLASSES.contains(name)) {
      return true;
    }
    // A nested class of a parent-first class resolves parent-first too (e.g. InterceptorHolder$DispatchView).
    int dollar = name.indexOf('$');
    if (dollar > 0 && PARENT_FIRST_CLASSES.contains(name.substring(0, dollar))) {
      return true;
    }
    for (String prefix : PARENT_FIRST_PREFIXES) {
      if (name.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }
}
