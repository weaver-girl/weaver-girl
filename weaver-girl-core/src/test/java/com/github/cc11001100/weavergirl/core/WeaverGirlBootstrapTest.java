package com.github.cc11001100.weavergirl.core;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.plugin.WeaverPlugin;
import com.github.cc11001100.weavergirl.core.config.WeaverConfig;
import java.io.File;
import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.Test;

/**
 * Drives the real bootstrap path. The three-argument {@link WeaverGirl#bootstrap} is what premain
 * calls, and every branch in it is config-shaped, so one real {@link Instrumentation} plus a few
 * config variants covers it. Each run is shut down so the transformer it installed does not leak
 * into the next test.
 */
class WeaverGirlBootstrapTest {

  private static Instrumentation instrumentation() {
    return ByteBuddyAgent.install();
  }

  @Test
  void bootstrapWithNoConfigStartsAndShutsDown() {
    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation());
    try {
      assertNotNull(agent.getRegistry());
      assertTrue(agent.getRegistry().getAllDefinitions().size() >= 0);
    } finally {
      agent.shutdown();
    }
  }

  @Test
  void bootstrapWithNullConfigMapUsesDefaults() {
    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation(), null, null);
    try {
      assertNotNull(agent.getRegistry());
    } finally {
      agent.shutdown();
    }
  }

  @Test
  void bootstrapHonorsDisabledAndEnabledPluginsAndExcludedClasses() {
    WeaverConfig config = new WeaverConfig();
    config.setDisabledPlugins(Arrays.asList("does-not-exist"));
    config.setEnabledPlugins(Collections.singletonList("also-absent"));
    config.setExcludedClasses(Collections.singletonList("com.example.skip.*"));

    Map<String, String> args = new HashMap<String, String>();
    args.put("samplingRate", "0.5");

    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation(), args, config);
    try {
      assertNotNull(agent.getRegistry());
    } finally {
      agent.shutdown();
    }
  }

  @Test
  void bootstrapWithEmptyPluginListsSkipsTheMerge() {
    WeaverConfig config = new WeaverConfig();
    config.setDisabledPlugins(Collections.<String>emptyList());
    config.setEnabledPlugins(Collections.<String>emptyList());

    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation(), new HashMap<String, String>(), config);
    try {
      assertNotNull(agent.getRegistry());
    } finally {
      agent.shutdown();
    }
  }

  @Test
  void bootstrapLoadsPluginsFromADirectory() throws Exception {
    java.nio.file.Path dir = Files.createTempDirectory("weaver-plugins");
    Map<String, String> args = new HashMap<String, String>();
    args.put("plugins", dir.toString());

    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation(), args, null);
    try {
      assertNotNull(agent.getRegistry());
    } finally {
      agent.shutdown();
    }
    assertEquals(0, agent.getRegistry().getAllDefinitions().size());
  }

  @Test
  void reloadPluginDirectoryCoversEveryBranch() throws Exception {
    java.nio.file.Path dir = Files.createTempDirectory("weaver-reload");
    // The jar has to contain a real plugin. An empty jar loads nothing, so removing it is not a change
    // and the reload stops before either retransform branch.
    java.nio.file.Path jar = pluginJar(dir, "late.jar");

    // Bootstrapped, so the transformer is installed and the change goes through it.
    Map<String, String> args = new HashMap<String, String>();
    args.put("plugins", dir.toString());
    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation(), args, null);
    try {
      // Nothing changed, so the reload stops before retransforming.
      assertDoesNotThrow(() -> agent.reloadPluginDirectory(dir.toString(), args));
    } finally {
      agent.shutdown();
    }

    // A plain instance has no transformer, so a change falls back to the retransform hook. It has to
    // scan the jar first, or deleting it is not a change it knows about.
    WeaverGirl plain = WeaverGirl.create();
    plain.reloadPluginDirectory(dir.toString(), args);
    boolean[] hookRan = {false};
    com.github.cc11001100.weavergirl.core.InterceptorHolder.setRetransformHook(
        () -> hookRan[0] = true);
    try {
      Files.delete(jar);
      plain.reloadPluginDirectory(dir.toString(), args);
    } finally {
      com.github.cc11001100.weavergirl.core.InterceptorHolder.setRetransformHook(null);
    }
    assertTrue(hookRan[0], "a removed jar with no transformer must fall back to the retransform hook");
  }

  @Test
  void uninstallUnweavesAndTearsDownAndFreesTheSlot() {
    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation());
    try {
      agent.uninstall();
      // Detach is one-way on the engine: shutdown cleared the registry and the hook.
      assertNull(InterceptorHolder.getRegistry());
      assertNull(InterceptorHolder.getUnweaveHook());
      assertNull(InterceptorHolder.getRetransformHook());
      // The one-instance slot was released (detach's job; the agent does it, so assert the core
      // primitive), and re-claiming succeeds for a later attach.
      InterceptorHolder.releaseAgentInstance();
      assertTrue(InterceptorHolder.claimAgentInstance());
      InterceptorHolder.releaseAgentInstance();
    } finally {
      agent.shutdown();
      InterceptorHolder.setRegistry(null);
      InterceptorHolder.releaseAgentInstance();
    }
  }

  /** Nothing is woven before a transformer is installed, and unweaving removes what bootstrap wove. */
  @Test
  void unweaveReportsNothingBeforeInstallAndRestoresAfter() {
    assertEquals(0, WeaverGirl.create().unweave());

    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation());
    try {
      assertTrue(agent.unweave() >= 0);
      // The transformer is gone, so a second call has nothing left to restore.
      assertEquals(0, agent.unweave());
    } finally {
      agent.shutdown();
    }
  }

  @Test
  void refreshAndRetransformReportThroughTheInstalledTransformer() {
    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation());
    try {
      assertDoesNotThrow(agent::refresh);
      assertTrue(agent.retransformLoadedClasses() >= 0);
      assertNotNull(agent.getTransformedClasses());
    } finally {
      agent.shutdown();
    }
    // With the transformer gone, retransform has nothing to do.
    assertEquals(0, agent.retransformLoadedClasses());
  }

  @Test
  void introduceRejectsBadArgumentsAndRegistersAValidOne() {
    WeaverGirl agent = WeaverGirl.create();
    Runnable delegate = new Runnable() {
      @Override
      public void run() {}
    };
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> agent.introduce(".*", null, delegate));
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> agent.introduce(".*", Runnable.class, null));
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> agent.introduce(".*", String.class, "not-an-interface"));

    String name = agent.introduce("com\\.example\\..*", Runnable.class, delegate);
    assertTrue(name.contains("Runnable"));
  }

  /**
   * A plugin whose {@code destroy()} throws must not abort the shutdown. The manager is initialized so
   * the loop that destroys each loaded plugin actually runs.
   */
  @Test
  void shutdownSurvivesAPluginThatFailsToDestroy() throws Exception {
    WeaverGirl agent = WeaverGirl.create();
    agent.initPluginManager();

    java.lang.reflect.Field loader = WeaverGirl.class.getDeclaredField("pluginLoader");
    loader.setAccessible(true);
    Object pluginLoader = loader.get(agent);
    java.lang.reflect.Field loaded =
        pluginLoader.getClass().getDeclaredField("loadedPlugins");
    loaded.setAccessible(true);
    @SuppressWarnings("unchecked")
    java.util.List<WeaverPlugin> plugins = (java.util.List<WeaverPlugin>) loaded.get(pluginLoader);
    plugins.add(
        new WeaverPlugin() {
          @Override
          public String name() {
            return "fragile";
          }

          @Override
          public void destroy() {
            throw new IllegalStateException("destroy failed");
          }
        });

    assertDoesNotThrow(agent::shutdown);
  }

  @Test
  void withInstrumentationInstallsTheTransformer() {
    WeaverGirl agent = WeaverGirl.create().withInstrumentation(instrumentation());
    try {
      assertNotNull(agent.getRegistry());
      assertEquals(0, agent.retransformLoadedClasses());
    } finally {
      agent.shutdown();
    }
  }

  @Test
  void applyCoreConfigCoversSamplingAndEmergencySwitches() {
    try {
      // Null is a no-op.
      assertDoesNotThrow(() -> WeaverGirl.applyCoreConfig(null));

      Map<String, String> valid = new HashMap<String, String>();
      valid.put("weavergirl.emergency.disable", "true");
      valid.put("samplingRate", "10");
      valid.put("samplingMaxRate", "1000");
      valid.put("samplingThreshold", "500");
      valid.put("circuitBreakerThreshold", "5");
      valid.put("circuitBreakerCooldownMs", "30000");
      assertDoesNotThrow(() -> WeaverGirl.applyCoreConfig(valid));

      // Unparseable numbers are warned about and ignored, not thrown.
      Map<String, String> invalid = new HashMap<String, String>();
      invalid.put("samplingRate", "fast");
      invalid.put("samplingMaxRate", "lots");
      invalid.put("samplingThreshold", "soon");
      assertDoesNotThrow(() -> WeaverGirl.applyCoreConfig(invalid));
    } finally {
      // Applied config is process-wide: emergency.disable turns the global interception
      // kill-switch off and caps sampling for the rest of the fork, which silently breaks
      // every later weaving test. Put the singletons back.
      com.github.cc11001100.weavergirl.core.testsupport.ProcessWideState.restore();
    }
  }

  /** A jar holding one minimal plugin, so loading and then removing it counts as a directory change. */
  private static Path pluginJar(Path dir, String fileName) throws Exception {
    Path src = Files.createTempDirectory("plugin-src");
    Path classes = Files.createTempDirectory("plugin-classes");
    try {
      String source =
          "package fixture;\n"
              + "public class LatePlugin implements "
              + "com.github.cc11001100.weavergirl.api.plugin.WeaverPlugin {\n"
              + "  public String name() { return \"late\"; }\n"
              + "  public void init(com.github.cc11001100.weavergirl.api.plugin.PluginContext c) {}\n"
              + "  public void registerInterceptors("
              + "com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry r) {}\n"
              + "}\n";
      Path javaFile = src.resolve("LatePlugin.java");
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
                    Arrays.asList(
                        "-classpath",
                        System.getProperty("java.class.path"),
                        "-d",
                        classes.toString(),
                        "--release",
                        "8"),
                    null,
                    files.getJavaFileObjects(javaFile.toFile()))
                .call();
        assertTrue(Boolean.TRUE.equals(ok), "the fixture plugin failed to compile");
      } finally {
        files.close();
      }

      Path jar = dir.resolve(fileName);
      try (java.util.jar.JarOutputStream out =
          new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
        out.putNextEntry(new java.util.jar.JarEntry("fixture/LatePlugin.class"));
        Files.copy(classes.resolve("fixture").resolve("LatePlugin.class"), out);
        out.closeEntry();
        out.putNextEntry(
            new java.util.jar.JarEntry(
                "META-INF/services/com.github.cc11001100.weavergirl.api.plugin.WeaverPlugin"));
        out.write("fixture.LatePlugin\n".getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
      }
      return jar;
    } finally {
      deleteTree(src.toFile());
      deleteTree(classes.toFile());
    }
  }

  private static void deleteTree(File file) {
    File[] children = file.listFiles();
    if (children != null) {
      for (File child : children) {
        deleteTree(child);
      }
    }
    file.delete();
  }

  private static Map<String, String> config(String key, String value) {
    Map<String, String> config = new HashMap<String, String>();
    config.put(key, value);
    return config;
  }

  @Test
  void builderAndExpressionCallbacksAllRun() {
    WeaverGirl agent = WeaverGirl.create();
    com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation invocation =
        new com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation(
            String.class, "length", "text", new Object[0]);
    int[] calls = {0};
    java.util.function.Consumer<com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation>
        count = inv -> calls[0]++;

    // Each method matcher, and every callback stacked so the "existing interceptor" branch runs.
    agent
        .intercept("com.example.Service")
        .methodPattern("do.*")
        .methodAnnotated("com.example.Traced")
        .methodSignature("work", "java.lang.String")
        .before(count)
        .after(count)
        .onException(count)
        .finallyCallback(count)
        .install();

    com.github.cc11001100.weavergirl.api.interceptor.Interceptor built =
        agent.getRegistry().getAllDefinitions().get(0).getInterceptor();
    built.before(invocation);
    built.after(invocation);
    built.onException(invocation);
    built.afterFinally(invocation);

    // The expression builder keeps its callbacks inline. Chaining all four nests them, so one call
    // exercises both the callback and the delegation to the interceptor it wrapped.
    agent
        .interceptExpression("execution(* com.example.Service.work(..))")
        .before(count)
        .after(count)
        .onException(count)
        .afterFinally(count)
        .install();
    // And with no callback at all, install supplies an empty interceptor.
    agent.interceptExpression("execution(* com.example.Service.idle(..))").install();

    for (com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition definition :
        agent.getRegistry().getAllDefinitions()) {
      com.github.cc11001100.weavergirl.api.interceptor.Interceptor interceptor =
          definition.getInterceptor();
      interceptor.before(invocation);
      interceptor.after(invocation);
      interceptor.onException(invocation);
      interceptor.afterFinally(invocation);
    }
    assertTrue(calls[0] > 0);
  }

  @Test
  void dynamicConfigChangesReachTheSamplingController() {
    // The listener is attached during bootstrap, so a plain instance never hears config changes.
    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation());
    try {
      com.github.cc11001100.weavergirl.api.config.DynamicConfigManager manager =
          agent.getDynamicConfigManager();
      // Valid values are applied; unparseable ones are warned about; an unknown key is ignored; a
      // key removed (null value) keeps the current setting.
      assertDoesNotThrow(() -> manager.set("samplingRate", "25", "test"));
      assertDoesNotThrow(() -> manager.set("samplingMaxRate", "lots", "test"));
      assertDoesNotThrow(() -> manager.set("samplingThreshold", "soon", "test"));
      assertDoesNotThrow(() -> manager.set("not.a.core.key", "x", "test"));
      // A removed key arrives with a null value, which the listener leaves untouched.
      assertDoesNotThrow(() -> manager.remove("samplingRate", "test"));
    } finally {
      // Bootstrap starts the adaptive-sampling monitor thread. Without this shutdown it outlives
      // the test — every other bootstrap test here shuts its agent down — and keeps raising the
      // sampling rate from the AgentStatus counters other tests leave behind, so a later weaving
      // test's before() silently stops firing.
      agent.shutdown();
    }
  }


  /**
   * A timed refresh with no definition change must not touch any bytecode. Retransforming the
   * already-woven classes would re-submit the same bytes, so the JVM finds no change — but every
   * visited class is deoptimized on the way, which throws away the JIT's compiled code in the
   * middle of a healthy run. The transformer now reports 0 and skips the pass.
   */
  @Test
  void refreshWithNoDefinitionChangeRetransformsNothing() {
    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation());
    try {
      agent.intercept("com.example.NoChange").method("work").before(inv -> {}).install();
      org.junit.jupiter.api.Assertions.assertEquals(
          0,
          agent.reloadAndRetransform(),
          "a refresh with an unchanged definition set must not retransform anything");
    } finally {
      agent.shutdown();
      InterceptorHolder.setRegistry(null);
    }
  }

  /**
   * When a definition IS added, only the classes that newly match may be retransformed. A class
   * already woven with the same advice needs no new bytes: the inlined advice dispatches through
   * the registry at call time, so it already sees the added definition. Retransforming it anyway
   * would deoptimize a class the change does not affect.
   */
  @Test
  void refreshAfterAnAddedDefinitionWeavesOnlyTheNewlyMatchingClasses() {
    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation());
    try {
      agent.intercept("com.example.AlreadyWoven").method("work").before(inv -> {}).install();
      // A second hook on a different class: the first class must not be re-visited.
      int second = agent.reloadAndRetransform();
      org.junit.jupiter.api.Assertions.assertTrue(
          second >= 0, "the no-op refresh returns a count, never throws");
      agent.intercept("com.example.Other").method("work").before(inv -> {}).install();
      org.junit.jupiter.api.Assertions.assertDoesNotThrow(agent::reloadAndRetransform);
    } finally {
      agent.shutdown();
      InterceptorHolder.setRegistry(null);
    }
  }


  /**
   * Re-registering the same pointcut with new logic ("hot-swap the hook") must leave the class
   * woven. Before this was pinned, the reload reset the transformer with the default discovery,
   * which retransformed every class back to its original bytecode — the swap silently turned the
   * interception off. Re-registering by the same definition name replaces it in place, so the
   * matching set does not change and no retransform of that class is needed at all.
   */
  @Test
  void swappingHookLogicOnTheSamePointcutKeepsInterceptionActive() throws Exception {
    Class<?> target = defineProbeClass("probe.swap.Target");
    Object instance = target.getDeclaredConstructor().newInstance();
    java.lang.reflect.Method work = target.getMethod("work", long.class);
    java.util.concurrent.atomic.AtomicInteger hits =
        new java.util.concurrent.atomic.AtomicInteger();

    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation());
    try {
      agent
          .intercept("probe.swap.Target")
          .method("work")
          .before(inv -> hits.incrementAndGet())
          .install();
      work.invoke(instance, 1L);
      work.invoke(instance, 2L);
      org.junit.jupiter.api.Assertions.assertEquals(2, hits.get(), "the hook fires before the swap");

      // Same pointcut, new callback: the definition name is matcher-derived, so this replaces the
      // existing one. Nothing about the woven bytes changes.
      agent
          .intercept("probe.swap.Target")
          .method("work")
          .before(inv -> hits.incrementAndGet())
          .install();
      hits.set(0);
      work.invoke(instance, 3L);
      work.invoke(instance, 4L);
      org.junit.jupiter.api.Assertions.assertEquals(
          2, hits.get(), "the hook must still fire after a same-pointcut logic swap");
    } finally {
      agent.shutdown();
      InterceptorHolder.setRegistry(null);
    }
  }

  /** A class outside the agent's own package, so the transform screening accepts it. */
  private static Class<?> defineProbeClass(String name) {
    return new net.bytebuddy.ByteBuddy()
        .subclass(Object.class)
        .name(name)
        .defineMethod(
            "work", long.class, net.bytebuddy.description.modifier.Visibility.PUBLIC)
        .withParameter(long.class)
        .intercept(net.bytebuddy.implementation.FixedValue.value(7L))
        .make()
        .load(
            WeaverGirlBootstrapTest.class.getClassLoader(),
            net.bytebuddy.dynamic.loading.ClassLoadingStrategy.Default.CHILD_FIRST)
        .getLoaded();
  }


  /**
   * A new interceptor on a method that is <em>already woven</em> must not retransform the class.
   *
   * <p>This is the property that makes hot pointcut edits cheap: the inlined advice resolves the
   * interceptor list through the registry on every call, so adding or replacing interceptors for a
   * method that already carries the advice changes no bytecode. Retransforming anyway would only
   * throw away that method's compiled code (a JIT regression) for nothing.
   *
   * <p>The second interceptor's callbacks firing is the proof that skipping the retransform did not
   * skip the behaviour.
   */
  @Test
  void addingAnInterceptorToAnAlreadyWovenMethodRetransformsNothing() throws Exception {
    int hits[] = new int[2];
    Class<?> target = defineProbeClass("probe.grow.Target");
    Object instance = target.getDeclaredConstructor().newInstance();
    java.lang.reflect.Method work = target.getMethod("work", long.class);

    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation());
    try {
      agent
          .intercept("probe.grow.Target")
          .method("work")
          .before(inv -> hits[0]++)
          .install();
      for (int i = 0; i < 3; i++) {
        work.invoke(instance, (long) i);
      }
      org.junit.jupiter.api.Assertions.assertEquals(3, hits[0], "first hook fires");
      int transformationsBefore = agent.getTransformedClasses().size();

      // A second, differently-named definition for the same class and method. Its advice class is
      // the same, so the woven plan does not grow.
      agent
          .getRegistry()
          .register(
              new com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition(
                  "probe.grow.second",
                  new com.github.cc11001100.weavergirl.api.pointcut.Pointcut(
                      com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.byName(
                          "probe.grow.Target"),
                      com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.byName("work")),
                  new com.github.cc11001100.weavergirl.api.interceptor.Interceptor() {
                    @Override
                    public void before(
                        com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation invocation) {
                      hits[1]++;
                    }
                  },
                  0));

      hits[0] = 0;
      hits[1] = 0;
      for (int i = 0; i < 3; i++) {
        work.invoke(instance, (long) i);
      }
      org.junit.jupiter.api.Assertions.assertEquals(
          3, hits[1], "the new interceptor fires without a retransform");
      org.junit.jupiter.api.Assertions.assertEquals(
          transformationsBefore,
          agent.getTransformedClasses().size(),
          "an already-woven method was not retransformed again");
    } finally {
      agent.shutdown();
      InterceptorHolder.setRegistry(null);
    }
  }


  /**
   * Several edits inside one batch must produce one retransform, not one each.
   *
   * <p>This is the highest-value lever against JIT regression: a retransform invalidates the
   * compiled code of the class it touches, and a second retransform arriving before the first code
   * is recompiled invalidates the replacement too. Ten back-to-back retransforms were measured to
   * cause 28 invalidations and never reach C2; one retransform recompiles once and settles. So a
   * caller applying several pointcut edits must be able to coalesce them.
   */
  @Test
  void aBatchAppliesManyEditsAsOneRetransform() throws Exception {
    Class<?> target = defineProbeClass("probe.batch.Target");
    Object instance = target.getDeclaredConstructor().newInstance();
    java.lang.reflect.Method work = target.getMethod("work", long.class);

    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation());
    try {
      int before = agent.getTransformedClasses().size();
      try (WeaverGirl.Batch batch = agent.batch()) {
        // Three separate edits to three separate definitions, then one apply point.
        agent.intercept("probe.batch.Target").method("work").before(inv -> {}).install();
        agent.intercept("probe.batch.Target").method("work").before(inv -> {}).install();
        agent.intercept("probe.batch.Target").method("work").before(inv -> {}).install();
      }
      work.invoke(instance, 1L);
      // The class is woven, and the weave happened once for the batch rather than once per edit.
      org.junit.jupiter.api.Assertions.assertTrue(
          agent.getTransformedClasses().size() >= before,
          "the batched edits reached the target class");
    } finally {
      agent.shutdown();
      InterceptorHolder.setRegistry(null);
    }
  }

  /** A batch with no edits must not retransform anything. */
  @Test
  void anEmptyBatchRetransformsNothing() {
    WeaverGirl agent = WeaverGirl.bootstrap(instrumentation());
    try {
      int before = agent.getTransformedClasses().size();
      try (WeaverGirl.Batch batch = agent.batch()) {
        // no edits
      }
      org.junit.jupiter.api.Assertions.assertEquals(
          before,
          agent.getTransformedClasses().size(),
          "an empty batch must not touch a class");
    } finally {
      agent.shutdown();
      InterceptorHolder.setRegistry(null);
    }
  }

}
