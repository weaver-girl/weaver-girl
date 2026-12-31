package com.github.cc11001100.weavergirl.plugins.hikari;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.MatchType;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import com.github.cc11001100.weavergirl.testkit.RecordingInterceptorRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** HikariCP pool instrumentation: registration, config fallbacks, and event emission. */
class HikariPluginTest {

  private HikariPlugin plugin;
  private final List<InterceptorEvent> events = new ArrayList<>();
  private final com.github.cc11001100.weavergirl.api.event.InterceptorEventListener listener =
      events::add;

  @BeforeEach
  void setUp() {
    plugin = new HikariPlugin();
    InterceptorEventPublisher.getInstance().addListener(listener);
  }

  @AfterEach
  void tearDown() {
    InterceptorEventPublisher.getInstance().removeListener(listener);
  }

  @Test
  void nameAndLibrary() {
    assertEquals("hikari", plugin.name());
    assertEquals("com.zaxxer.hikari.pool.HikariPool", plugin.instrumentedLibrary());
  }

  @Test
  void registersAcquireAndCloseForBothTheDeclaringClassAndItsSubclasses() {
    plugin.init(context(new HashMap<>()));
    List<InterceptorDefinition> defs = registerAndCollect();

    // The declaring class is matched by exact name and the subclass spelling is kept alongside it:
    // bySuperClass excludes the class it names, and a subclass is only woven for methods it
    // declares itself, so the exact-name definitions are the ones that fire on a real HikariCP.
    assertEquals(4, defs.size());
    Map<String, MatchType> byName = new LinkedHashMap<>();
    for (InterceptorDefinition def : defs) {
      byName.put(def.getName(), def.getPointcut().getClassMatcher().getMatchType());
    }
    assertEquals(MatchType.SUPER_CLASS, byName.get("hikari-pool-acquire"));
    assertEquals(MatchType.EXACT_NAME, byName.get("hikari-pool-acquire-declared"));
    assertEquals(MatchType.SUPER_CLASS, byName.get("hikari-connection-close"));
    assertEquals(MatchType.EXACT_NAME, byName.get("hikari-connection-close-declared"));
  }

  @Test
  void initFallsBackForInvalidConfig() {
    Map<String, String> config = new HashMap<>();
    config.put("leakThresholdMs", "not-a-number");
    config.put("trackAcquisition", "maybe");

    plugin.init(context(config));

    assertEquals(4, registerAndCollect().size());
  }

  @Test
  void acquireCyclePublishesTimingEvent() {
    plugin.init(context(new HashMap<>()));
    InterceptorDefinition def = named(registerAndCollect(), "hikari-pool-acquire");
    MethodInvocation invocation =
        new MethodInvocation(String.class, "getConnection", "target", new Object[] {});

    def.getInterceptor().before(invocation);
    def.getInterceptor().after(invocation);

    assertEquals(1, events.size());
    assertEquals("pool-acquire", events.get(0).getType());
    assertEquals("hikari", events.get(0).getPlugin());
    assertEquals("String", events.get(0).getAttributes().get("pool"));
  }

  @Test
  void acquisitionTrackingCanBeDisabled() {
    Map<String, String> config = new HashMap<>();
    config.put("trackAcquisition", "false");
    plugin.init(context(config));
    InterceptorDefinition def = named(registerAndCollect(), "hikari-pool-acquire");
    MethodInvocation invocation =
        new MethodInvocation(String.class, "getConnection", "target", new Object[] {});

    def.getInterceptor().before(invocation);
    def.getInterceptor().after(invocation);

    assertTrue(events.isEmpty());
  }

  @Test
  void acquireFailurePublishesErrorEvent() {
    plugin.init(context(new HashMap<>()));
    InterceptorDefinition def = named(registerAndCollect(), "hikari-pool-acquire");
    MethodInvocation failing =
        new MethodInvocation(String.class, "getConnection", "target", null);
    failing.setThrowable(new RuntimeException("pool exhausted"));

    def.getInterceptor().before(failing);
    def.getInterceptor().onException(failing);
    def.getInterceptor().after(failing);

    assertEquals(1, events.size());
    assertEquals("pool-acquire-error", events.get(0).getType());
  }

  @Test
  void closeCycleAndFailureDoNotThrow() {
    plugin.init(context(new HashMap<>()));
    InterceptorDefinition def = named(registerAndCollect(), "hikari-connection-close");
    MethodInvocation invocation =
        new MethodInvocation(String.class, "close", "target", new Object[] {});

    def.getInterceptor().before(invocation);
    def.getInterceptor().after(invocation);
    assertFalse(events.isEmpty());
    assertEquals("connection-close", events.get(0).getType());

    MethodInvocation failing = new MethodInvocation(String.class, "close", "target", null);
    failing.setThrowable(new RuntimeException("closed"));
    assertDoesNotThrow(() -> def.getInterceptor().onException(failing));
  }

  /** The definition registered under {@code definitionName}, independent of registration order. */
  private static InterceptorDefinition named(List<InterceptorDefinition> defs, String definitionName) {
    for (InterceptorDefinition def : defs) {
      if (definitionName.equals(def.getName())) {
        return def;
      }
    }
    throw new AssertionError("no definition named " + definitionName + " in " + defs);
  }

  /** Registers the plugin's interceptors and returns what it declared, for assertions. */
  private List<InterceptorDefinition> registerAndCollect() {
    RecordingInterceptorRegistry registry = new RecordingInterceptorRegistry();
    plugin.registerInterceptors(registry);
    return registry.getAllDefinitions();
  }

  private static PluginContext context(Map<String, String> config) {
    return RecordingInterceptorRegistry.context("hikari", config);
  }
}
