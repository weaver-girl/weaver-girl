// weaver-girl-agent/src/main/java/com/github/cc11001100/weavergirl/agent/WeaverGirlAgent.java
package com.github.cc11001100.weavergirl.agent;

import com.github.cc11001100.weavergirl.api.taint.TaintBridgeClasses;
import com.github.cc11001100.weavergirl.core.WeaverGirl;
import com.github.cc11001100.weavergirl.core.config.WeaverConfig;
import com.github.cc11001100.weavergirl.core.config.YamlConfigLoader;
import java.io.*;
import java.lang.instrument.Instrumentation;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Java Agent entry point. Supports both premain (startup-time) and agentmain (runtime attach)
 * modes.
 *
 * <p>Usage:
 *
 * <pre>
 *   java -javaagent:weaver-girl-agent.jar -jar app.jar
 *   java -javaagent:weaver-girl-agent.jar=config=/path/to/weaver.yml -jar app.jar
 *   java -javaagent:weaver-girl-agent.jar=config=/path/to/weaver.yml,watch=true -jar app.jar
 *   java -javaagent:weaver-girl-agent.jar=config=/path/to/weaver.yml,plugins=/path/to/plugins -jar app.jar
 *   java -javaagent:weaver-girl-agent.jar=annotationPackages=com.example.hooks;com.example.aspects -jar app.jar
 * </pre>
 */
public class WeaverGirlAgent {

  private static final Logger log = LoggerFactory.getLogger(WeaverGirlAgent.class);

  /**
   * Premain entry — called before application main() when using -javaagent flag.
   *
   * <p>Boots the agent body in an {@link
   * com.github.cc11001100.weavergirl.agent.classloader.AgentClassLoader isolated child-first
   * ClassLoader} so the agent's ByteBuddy and internals are not resolved against the host's system
   * ClassLoader. The advice-bridge classes stay parent-first on the system loader, so interception
   * wiring is unchanged. If the isolated loader cannot be set up, it falls back to the system
   * loader.
   */
  public static void premain(String agentArgs, Instrumentation instrumentation) {
    run(agentArgs, instrumentation, false);
  }

  /** Agentmain entry — called when dynamically attaching to a running JVM. */
  public static void agentmain(String agentArgs, Instrumentation instrumentation) {
    run(agentArgs, instrumentation, true);
  }

  /**
   * Boot the agent body in the isolated ClassLoader, invoking {@link #init} on the isolated copy of
   * this class. On any failure to build/use the isolated loader we fall back to running {@link
   * #init} directly on the system loader, so the agent always still functions.
   */
  private static void run(String agentArgs, Instrumentation instrumentation, boolean isAttach) {
    // Only one agent instance per JVM: a second dynamic attach (or an attach onto a
    // -javaagent-started agent) would install another transformer and load every plugin a second
    // time. Both copies write into the same parent-first InterceptorHolder, so events fire twice
    // and shutdown work is doubled. The flag lives in InterceptorHolder, not on this class: run()
    // executes on the system-loaded agent, but detach() runs on the isolated copy, so a static
    // here would be two fields and the detach would clear the wrong one. A repeated attach becomes
    // a no-op instead of corrupting the running agent.
    if (!com.github.cc11001100.weavergirl.core.InterceptorHolder.claimAgentInstance()) {
      java.util.logging.Logger.getLogger(WeaverGirlAgent.class.getName())
          .info(
              "WeaverGirl agent is already attached to this JVM; ignoring the repeated "
                  + (isAttach ? "dynamic attach" : "premain")
                  + ". Use POST /agent/uninstall to detach first.");
      return;
    }
    // Put the taint bridge on the bootstrap loader BEFORE anything else loads it. weaver-girl-api
    // is parent-first, so a copy defined by the system loader (the agent fat jar) would otherwise
    // win and split TaintBridge (system) from TaintBridge$Scope (bootstrap) — an IllegalAccessError
    // that silently disables every JDK string/process taint advice. Appending here, at premain time
    // and before the isolated loader exists, lets the bootstrap copy win the parents-first lookup.
    bootstrapTaintBridge(instrumentation);
    try {
      // Only the jars for enabled capabilities go on the isolated loader, so a capability that is
      // switched off is never loaded. The selection reads the config up front, but only as text:
      // parsing it into WeaverConfig here would define that class on the system loader and then
      // again inside the isolated loader, and the two copies are not the same class.
      java.util.List<java.io.File> pluginJars = java.util.Collections.emptyList();
      com.github.cc11001100.weavergirl.agent.classloader.AgentClassLoader iso =
          com.github.cc11001100.weavergirl.agent.classloader.AgentClassLoader.create(
              WeaverGirlAgent.class, pluginJars);
      Class<?> agentCls = Class.forName(WeaverGirlAgent.class.getName(), true, iso);
      java.lang.reflect.Method init =
          agentCls.getDeclaredMethod("init", String.class, Instrumentation.class, Boolean.TYPE);
      init.setAccessible(true);
      // While the isolated copy runs, its thread context loader is the isolated loader. Shaded
      // libraries (SnakeYAML resolving the YAML root type) load classes from the context loader
      // first and only then fall back to Class.forName, which would define them on the system
      // loader — a second copy of a class this loader already has, and a ClassCastException between
      // the two.
      ClassLoader previous = Thread.currentThread().getContextClassLoader();
      Thread.currentThread().setContextClassLoader(iso);
      try {
        init.invoke(null, agentArgs, instrumentation, isAttach);
      } finally {
        Thread.currentThread().setContextClassLoader(previous);
      }
      return;
    } catch (Throwable t) {
      // Isolation setup failed (e.g. agent jar location undetectable, or a class
      // could not be resolved in the isolated loader). Fall back to the system
      // loader so the agent still attaches. Use JUL (no slf4j dependency here).
      java.util.logging.Logger.getLogger(WeaverGirlAgent.class.getName())
          .warning("Isolated agent ClassLoader unavailable; running on the system loader: " + t);
    }
    init(agentArgs, instrumentation, isAttach);
  }

  /**
   * The append-only taint classes that must live on the bootstrap loader, from this jar.
   *
   * <p>Read from {@link TaintBridgeClasses} rather than spelled out here: this list and the core
   * bootstrap's copy drifted once, and a class missing from either one makes {@code TaintBridge}'s
   * static initialiser throw {@code NoClassDefFoundError} on the first request. The entry point runs
   * before the isolated loader exists, so the API class is resolved on the system loader — which is
   * where this jar ships it.
   */
  private static final String[] TAINT_BRIDGE_RESOURCES = TaintBridgeClasses.resources();

  /** A strong reference to the bootstrap bridge jar; the bootstrap loader reads it lazily. */
  private static java.util.jar.JarFile taintBridgeJar;

  /**
   * Append the taint bridge to the bootstrap loader from this agent jar. Idempotent: if the classes
   * are already bootstrap-resolvable this does nothing. Failure is non-fatal (logged, taint stays
   * off) so the agent still attaches.
   */
  private static synchronized void bootstrapTaintBridge(Instrumentation instrumentation) {
    if (instrumentation == null || TAINT_BRIDGE_RESOURCES.length == 0) {
      return;
    }
    try {
      // Already on bootstrap? Then nothing to do.
      Class.forName("com.github.cc11001100.weavergirl.api.taint.TaintBridge", false, null);
      return;
    } catch (ClassNotFoundException notYet) {
      // fall through to append
    }
    try {
      java.io.File jar = java.io.File.createTempFile("weaver-taint-bridge-", ".jar");
      jar.deleteOnExit();
      java.util.jar.JarOutputStream out =
          new java.util.jar.JarOutputStream(new java.io.FileOutputStream(jar));
      try {
        byte[] buf = new byte[4096];
        for (String resource : TAINT_BRIDGE_RESOURCES) {
          java.io.InputStream in = WeaverGirlAgent.class.getClassLoader().getResourceAsStream(resource);
          if (in == null) {
            throw new IllegalStateException("missing taint bridge class: " + resource);
          }
          try {
            out.putNextEntry(new java.util.jar.JarEntry(resource));
            int n;
            while ((n = in.read(buf)) != -1) {
              out.write(buf, 0, n);
            }
            out.closeEntry();
          } finally {
            in.close();
          }
        }
      } finally {
        out.close();
      }
      taintBridgeJar = new java.util.jar.JarFile(jar);
      instrumentation.appendToBootstrapClassLoaderSearch(taintBridgeJar);
    } catch (Throwable failed) {
      java.util.logging.Logger.getLogger(WeaverGirlAgent.class.getName())
          .warning("Bootstrap taint bridge append failed (taint stays off): " + failed);
    }
  }

  private static void init(String agentArgs, Instrumentation instrumentation, boolean isAttach) {
    try {
      // Banner with version
      String version = WeaverGirlAgent.class.getPackage().getImplementationVersion();
      if (version == null) version = "1.0.0-SNAPSHOT";
      log.info(
          "WeaverGirl agent v{} initializing... ({})",
          version,
          isAttach ? "dynamic attach" : "premain");

      LaunchConfig launch = resolveLaunchConfig(agentArgs);

      WeaverGirl weaverGirl = WeaverGirl.bootstrap(instrumentation, launch.args, launch.weaverConfig);

      // Detach path: the diagnostics plugin's POST /agent/uninstall calls this hook to unweave and
      // tear the engine down without a process restart. The plugin is loaded inside the isolated
      // loader, so the hook is published on parent-first InterceptorHolder, which both sides share.
      // detach() also releases the one-instance guard so a later attach is accepted again.
      com.github.cc11001100.weavergirl.core.InterceptorHolder.setUnweaveHook(
          () -> detach(weaverGirl));

      // A config reload (the config-watch plugin) retransforms already-loaded classes through this
      // hook. The plugin has no agent instance of its own, so the agent installs the callback here,
      // once the transformer exists. It goes on InterceptorHolder because that class is resolved
      // parent-first: the plugin, loaded inside the isolated loader, and this code see the same one.
      // The hook rebuilds the matcher chain first: a reload can add definitions (YAML edit, a
      // plugin registering at runtime), and the chain installed at startup cannot see them.
      com.github.cc11001100.weavergirl.core.InterceptorHolder.setRetransformHook(
          () -> weaverGirl.reloadAndRetransform());
      // Reload paths that make several edits at once (a config reload replacing N definitions) open
      // a window and flush it, so they cost one retransform instead of one per definition.
      com.github.cc11001100.weavergirl.core.InterceptorHolder.setCoalesceBeginHook(
          () -> {
            if (weaverGirl.getTransformer() != null) {
              weaverGirl.getTransformer().beginCoalescing();
            }
          });
      com.github.cc11001100.weavergirl.core.InterceptorHolder.setCoalesceFlushHook(
          () -> {
            if (weaverGirl.getTransformer() != null) {
              weaverGirl.getTransformer().flushPendingRetransform();
            }
          });

      // Now register interceptors from YAML config (registry is available)
      if (launch.configPath != null) {
        YamlConfigLoader configLoader = new YamlConfigLoader();
        int beforeCount = weaverGirl.getRegistry().getAllDefinitions().size();
        configLoader.loadFromFile(launch.configPath, weaverGirl.getRegistry());
        int afterCount = weaverGirl.getRegistry().getAllDefinitions().size();
        log.info("Loaded {} interceptor definitions from YAML config", afterCount - beforeCount);

        // Config hot-reload (watch=true) is the config-watch plugin's job. It reloads the YAML and
        // retransforms already-loaded classes itself, so there is nothing to start here.
      }

      // Drop-in plugins (plugins=<dir>) are loaded inside bootstrap, before the transformer is
      // installed. Loading them here would register interceptors the installed transformer never
      // applies.

      // @WeaveClass scanning (annotationPackages) is the annotation-scan plugin's job.

      // If dynamically attached, retransform already-loaded classes
      if (isAttach) {
        int retransformed = weaverGirl.retransformLoadedClasses();
        log.info("Retransformed {} already-loaded classes for dynamic attach", retransformed);
      } else {
        scheduleLateClassSweep(weaverGirl);
      }

      // The management REST API (apiPort) is the management-api plugin's job, the liveness and readiness
      // probes (healthPort) are the health plugin's, and /stats, /metrics and the interception toggle
      // (diagnosticsPort) are the diagnostics plugin's.

      installShutdownHook(weaverGirl);

      // Last on the startup path: re-condition the woven JDK methods for request traffic. The taint
      // install warmed its helpers at the end of its own install, but plugin scanning continued
      // afterwards and every scope-free String/StringBuilder call it made lets HotSpot fold the
      // inlined ArrayDeque.isEmpty to "always true"; the first request with a scope then flips it
      // (measured with -XX:+LogCompilation as unstable_if under TaintBridge.hasAnyMark). Running
      // the warm-up here makes it the last observation before a request arrives. No-op without
      // taint; a failure only costs the one deopt it was meant to prevent.
      try {
        com.github.cc11001100.weavergirl.core.taint.TaintInstrumentation.warmForTraffic();
      } catch (Throwable ignored) {
        // An optimisation only; the engine works without it.
      }

      log.info(
          "WeaverGirl agent initialized with {} interceptor definitions",
          weaverGirl.getRegistry().getAllDefinitions().size());
    } catch (Throwable t) {
      // Agent init failure must NOT crash the target application
      // Log the error but allow the JVM to continue
      // Release the one-instance guard so a corrected re-attach is not silently ignored.
      com.github.cc11001100.weavergirl.core.InterceptorHolder.releaseAgentInstance();
      try {
        System.err.println("[weaver-girl] FATAL: Agent initialization failed: " + t.getMessage());
        t.printStackTrace(System.err);
      } catch (Exception e) {
        // Even logging failed — silently continue
      }
    }
  }

  /**
   * Schedules one delayed sweep of already-loaded classes after premain.
   *
   * <p>Premain installs the engine with {@code eagerRetransform=false}: the scan is skipped on the
   * premise that nothing a plugin targets is loaded yet. That premise is false for the application
   * itself — a static initialiser that builds its request catalogue (or any {@code Class.forName})
   * can define the very classes the rules name while premain is still running, and a class the
   * engine has already seen as "unmatched and unloaded" never gets a second chance. The result was
   * a whole family of rules that silently never fired.
   *
   * <p>The delayed sweep re-asks the registry against every loaded class once the application
   * has had time to define its own. Off with {@code -Dweavergirl.lateSweep=false}; the delay is
   * {@code -Dweavergirl.lateSweepDelayMs} (default 3000). It is a daemon so it never holds
   * shutdown, and a throw in it must not fail the agent.
   */
  private static void scheduleLateClassSweep(WeaverGirl weaverGirl) {
    if ("false".equalsIgnoreCase(System.getProperty("weavergirl.lateSweep"))) {
      return;
    }
    final long[] delay = {3000L};
    try {
      String configured = System.getProperty("weavergirl.lateSweepDelayMs");
      if (configured != null) {
        delay[0] = Long.parseLong(configured.trim());
      }
    } catch (NumberFormatException ignored) {
      delay[0] = 3000L;
    }
    Thread sweep = new Thread(() -> {
      try {
        Thread.sleep(delay[0]);
      } catch (InterruptedException ignored) {
        Thread.currentThread().interrupt();
        return;
      }
      try {
        int retransformed = weaverGirl.retransformLoadedClasses();
        if (retransformed > 0) {
          log.info("Late sweep retransformed {} classes defined after premain", retransformed);
        }
      } catch (Throwable ignored) {
        // A sweep failure must not surface in the host application.
      }
    }, "weaver-girl-late-class-sweep");
    sweep.setDaemon(true);
    sweep.start();
  }

  /** Parsed launch arguments and the YAML config they name (or null). */
  private static final class LaunchConfig {
    final Map<String, String> args;
    final String configPath;
    final WeaverConfig weaverConfig;

    LaunchConfig(Map<String, String> args, String configPath, WeaverConfig weaverConfig) {
      this.args = args;
      this.configPath = configPath;
      this.weaverConfig = weaverConfig;
    }
  }

  /**
   * Parse the agent arguments, apply the launch-time switches they carry (debug and the emergency
   * kill-switch), and load the YAML config they name — before bootstrap, so its settings can reach
   * the transformer's ignore matcher.
   */
  private static LaunchConfig resolveLaunchConfig(String agentArgs) {
    // Parse agent arguments
    Map<String, String> args = parseAgentArgs(agentArgs);
    if (agentArgs == null || agentArgs.isEmpty()) {
      log.info("No agent arguments provided — using built-in plugins only");
    }

    // Enable diagnostic mode if debug=true is passed
    if ("true".equals(args.get("debug"))) {
      System.setProperty("weavergirl.debug", "true");
      log.info("Diagnostic mode enabled (weavergirl.debug=true)");
    }

    // Emergency global kill-switch: start with interception disabled.
    // Triggered by agent arg emergencyDisable=true or -Dweavergirl.emergency.disable=true.
    // Flipped back on at runtime via POST /agent/interception on the health port.
    boolean emergencyDisable =
        "true".equalsIgnoreCase(args.get("emergencyDisable"))
            || "true".equalsIgnoreCase(System.getProperty("weavergirl.emergency.disable"));
    if (emergencyDisable) {
      com.github.cc11001100.weavergirl.core.InterceptorHolder.setInterceptionEnabled(
          false, "config:weavergirl.emergency.disable");
      log.warn("Agent starting with interception DISABLED (emergency mode)");
    }

    // Optional capabilities (jsonEvents, metricsPort, config watching, annotation scanning, the
    // management API) are plugins. They ship as their own jars and switch themselves on from these
    // same arguments, so nothing is wired here — a capability that is not configured never loads.

    // Determine YAML config path (before bootstrap so that
    // excludedClasses can be wired into the transformer's ignore matcher)
    String configPath = args.get("config");
    if (configPath == null
        && agentArgs != null
        && !agentArgs.isEmpty()
        && (agentArgs.endsWith(".yml") || agentArgs.endsWith(".yaml"))) {
      configPath = agentArgs;
    }

    // Parse config for agent-level settings (excludedClasses etc.)
    // without registering interceptors yet (registry not available until after bootstrap)
    WeaverConfig weaverConfig = null;
    if (configPath != null) {
      YamlConfigLoader configLoader = new YamlConfigLoader();
      weaverConfig = configLoader.parseFromFile(configPath);
      log.info("Config loaded from: {}", configPath);
    } else {
      log.info("No config file specified — built-in plugins will be used with defaults");
    }

    // Default deployment: when no plugins=<dir> is given but the agent ships a plugins/ directory
    // beside its jar, hand that directory to the plugin loader. Each jar then gets its own class
    // loader, so plugins cannot see one another's classes.
    if (args.get("plugins") == null) {
      java.io.File shipped = resolvePluginDirectory(WeaverGirlAgent.class);
      if (shipped != null) {
        args.put("plugins", shipped.getAbsolutePath());
        log.info("No plugins=<dir> given; isolating the shipped plugin directory {}", shipped);
      } else {
        // The agent jar carries no capability classes of its own: without plugins/ beside it every
        // built-in plugin is absent and the agent runs with zero interceptors. Silently "attaching
        // and instrumenting nothing" is the worst possible outcome, so say it loudly and name the
        // fix. Use JUL: slf4j may not even be configured yet at this point.
        java.util.logging.Logger.getLogger(WeaverGirlAgent.class.getName())
            .warning(
                "No plugins/ directory beside the agent jar ("
                    + agentLocation(WeaverGirlAgent.class)
                    + "). The agent carries no built-in capability classes, so it will run with "
                    + "ZERO interceptors and instrument nothing. Place the plugins/ directory next "
                    + "to the jar, or pass plugins=<dir> explicitly.");
      }
    }

    return new LaunchConfig(args, configPath, weaverConfig);
  }

  /** Cleanly destroy the loaded plugins when the JVM exits; must never throw. */
  private static void installShutdownHook(WeaverGirl weaverGirl) {
    // Register a shutdown hook to cleanly destroy plugins.
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  try {
                    log.info("WeaverGirl agent shutting down...");
                    // The management API, the config watcher, the health probes and the diagnostics
                    // endpoint stop themselves: each is a plugin,
                    // and shutdown() destroys every loaded plugin. Drop the reload hook first so a
                    // reload racing the shutdown cannot retransform into a stopped agent.
                    com.github.cc11001100.weavergirl.core.InterceptorHolder.setRetransformHook(
                        null);
                    weaverGirl.shutdown();
                    log.info("WeaverGirl agent shutdown complete");
                  } catch (Exception e) {
                    // Shutdown hook must not throw
                    System.err.println("[weaver-girl] Error during shutdown: " + e.getMessage());
                  }
                },
                "weaver-girl-shutdown"));
  }

  /**
   * Arguments whose value is a comma-separated list, so a bare token after one continues that list
   * rather than being dropped. {@code enabledPlugins=jdbc,servlet} is the form the README documents,
   * and splitting on every comma used to narrow that allowlist to its first name.
   */
  private static final java.util.Set<String> LIST_ARGUMENTS =
      new java.util.LinkedHashSet<>(java.util.Arrays.asList("enabledPlugins", "disabledPlugins"));

  /**
   * Parse agent arguments in key=value format separated by commas. Example:
   * "config=/path/to/weaver.yml,watch=true"
   *
   * <p>A comma also separates values inside a list argument — see {@link #LIST_ARGUMENTS}. A bare
   * token after such a key continues its value; after any other key it is ignored, as before. A bare
   * token naming a YAML file is read as {@code config}.
   */
  private static Map<String, String> parseAgentArgs(String agentArgs) {
    Map<String, String> result = new LinkedHashMap<>();
    if (agentArgs == null || agentArgs.isEmpty()) {
      return result;
    }
    // Handle key=value,key=value format; a token without '=' may continue a list value.
    String listKey = null;
    for (String part : agentArgs.split(",")) {
      int eq = part.indexOf('=');
      if (eq > 0) {
        String key = part.substring(0, eq).trim();
        result.put(key, part.substring(eq + 1).trim());
        listKey = LIST_ARGUMENTS.contains(key) ? key : null;
        continue;
      }
      // Handle bare path (e.g., just a .yml file path)
      String trimmed = part.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      if (trimmed.endsWith(".yml") || trimmed.endsWith(".yaml")) {
        result.put("config", trimmed);
        listKey = null;
      } else if (listKey != null) {
        result.put(listKey, result.get(listKey) + "," + trimmed);
      }
    }
    return result;
  }

  /**
   * The plugin jars that should be put on the isolated agent loader. Always empty: capability jars
   * are loaded only by {@code PluginLoader.loadPluginsFromDirectory}, one class loader per jar.
   *
   * <p>The directory is always handled by the plugin loader, including one the operator names
   * explicitly with {@code plugins=<dir>}. Preloading it onto the agent loader as well used to load
   * every plugin twice — two {@code init()} calls, two registered copies of each interceptor,
   * doubled shutdown work — which was reproduced with an explicit directory. The shipped
   * {@code plugins/} directory was already excluded; now every directory is.
   *
   * @param anchor a class packaged inside the agent jar, whose location finds the plugin directory
   * @return an empty list
   */
  static java.util.List<java.io.File> agentLoaderPluginJars(Class<?> anchor) {
    java.io.File pluginDir = resolvePluginDirectory(anchor);
    if (pluginDir == null) {
      return java.util.Collections.emptyList();
    }
    // The plugin collection is always loaded by PluginLoader.loadPluginsFromDirectory, which gives
    // each jar its own isolated PluginClassLoader and watches the directory. Preloading the same jars
    // onto the agent loader as well loads every plugin twice (two init() calls, two sets of
    // interceptors, double the shutdown work) — reproducibly, when plugins=<dir> names a directory
    // other than the shipped one. Nothing is ever preloaded: the directory path is the only path.
    log.info(
        "Plugin directory {} is loaded in isolation by the plugin loader; skipping the agent-loader"
            + " preload",
        pluginDir);
    return java.util.Collections.emptyList();
  }

  /** Whether two paths name the same directory, tolerating relative paths and symlinks. */
  static boolean sameDirectory(java.io.File first, java.io.File second) {
    try {
      return first.getCanonicalFile().equals(second.getCanonicalFile());
    } catch (java.io.IOException e) {
      return first.getAbsoluteFile().equals(second.getAbsoluteFile());
    }
  }

  /** The file or directory the agent was loaded from, for operator-facing messages. */
  private static String agentLocation(Class<?> anchor) {
    java.net.URL location = agentUrl(anchor);
    return location == null ? "(unknown location)" : new java.io.File(location.getPath()).getPath();
  }

  /** {@code plugins/} directory sitting next to the agent jar, or {@code null} when it isn't there. */
  private static java.io.File resolvePluginDirectory(Class<?> anchor) {
    java.net.URL location = agentUrl(anchor);
    if (location == null) {
      return null;
    }
    java.io.File agentPath = new java.io.File(location.getPath());
    java.io.File parent = agentPath.getParentFile();
    if (parent == null) {
      return null;
    }
    java.io.File pluginDir = new java.io.File(parent, "plugins");
    return pluginDir.isDirectory() ? pluginDir : null;
  }

  /** The file URL of the jar a class in this agent was loaded from, or {@code null}. */
  private static java.net.URL agentUrl(Class<?> anchor) {
    java.security.CodeSource cs =
        anchor.getProtectionDomain() != null ? anchor.getProtectionDomain().getCodeSource() : null;
    java.net.URL location = cs != null ? cs.getLocation() : null;
    return location != null && "file".equals(location.getProtocol()) ? location : null;
  }

  /**
   * Full detach after {@code POST /agent/uninstall}: unweave, tear the engine down, drop the
   * callbacks and release the one-instance guard so a later attach is accepted. Runs on the
   * isolated copy of this class; every field it touches lives on parent-first InterceptorHolder so
   * the system-loaded {@code run()} sees the release.
   */
  static void detach(WeaverGirl weaverGirl) {
    // Unweave before shutdown so the transformer is reset (classes restored) while the engine
    // still owns it; shutdown then destroys plugins and clears the registry.
    weaverGirl.uninstall();
    // Everything the inlined advice could reach is now empty. Clear the registry so a straggler
    // call in the gap before a re-attach reads "no interceptors" rather than a torn-down registry.
    com.github.cc11001100.weavergirl.core.InterceptorHolder.setRegistry(null);
    com.github.cc11001100.weavergirl.core.InterceptorHolder.setUnweaveHook(null);
    com.github.cc11001100.weavergirl.core.InterceptorHolder.setRetransformHook(null);
    com.github.cc11001100.weavergirl.core.InterceptorHolder.releaseAgentInstance();
  }
}
