package com.github.cc11001100.weavergirl.plugins.vertx;

import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.MatchType;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import com.github.cc11001100.weavergirl.testkit.RecordingInterceptorRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VertxPluginTest {

  private VertxPlugin plugin;

  @BeforeEach
  void setUp() {
    plugin = new VertxPlugin();
  }

  @Test
  void name_returnsVertx() {
    assertEquals("vertx", plugin.name());
  }

  @Test
  void instrumentedLibraries_coverBothTheCoreRequestAndTheOptionalRouteContext() {
    String[] libraries = plugin.instrumentedLibraries();
    assertEquals(2, libraries.length);
    assertEquals("io.vertx.core.http.HttpClientRequest", libraries[0]);
    assertEquals("io.vertx.ext.web.RoutingContext", libraries[1]);
  }

  @Test
  void init_defaultRegistersTheDeclaringClassAndTheInterface() {
    plugin.init(context(new HashMap<>()));
    List<InterceptorDefinition> defs = registerAndCollect();

    // The recording context reports every class as present, so the optional vertx-web half is
    // registered too: exact name + interface + route context.
    assertEquals(3, defs.size());
    assertEquals(MatchType.EXACT_NAME, defs.get(0).getPointcut().getClassMatcher().getMatchType());
    assertEquals(
        "io.vertx.core.http.impl.HttpClientRequestImpl",
        defs.get(0).getPointcut().getClassMatcher().getPattern());
    assertEquals(MatchType.INTERFACE, defs.get(1).getPointcut().getClassMatcher().getMatchType());
    assertEquals(MatchType.INTERFACE, defs.get(2).getPointcut().getClassMatcher().getMatchType());
  }

  @Test
  void init_enabledFalse_registersNothing() {
    Map<String, String> config = new HashMap<>();
    config.put("enabled", "false");
    plugin.init(context(config));
    assertTrue(registerAndCollect().isEmpty());
  }

  @Test
  void init_invalidThreshold_usesDefault() {
    Map<String, String> config = new HashMap<>();
    config.put("slowRequestThreshold", "slow");
    plugin.init(context(config));
    assertEquals(3, registerAndCollect().size());
    assertEquals(500L, plugin.getSlowRequestThresholdMs());
  }

  @Test
  void interceptor_requestCycleAndException_doNotThrow() {
    plugin.init(context(new HashMap<>()));
    InterceptorDefinition def = registerAndCollect().get(0);

    MethodInvocation request = new MethodInvocation(String.class, "sendHead", "target", new Object[] {});
    assertDoesNotThrow(
        () -> {
          def.getInterceptor().before(request);
          def.getInterceptor().after(request);
        });

    MethodInvocation failing = new MethodInvocation(String.class, "sendHead", "target", null);
    failing.setThrowable(new RuntimeException("connector closed"));
    assertDoesNotThrow(() -> def.getInterceptor().onException(failing));
  }

  /** Registers the plugin's interceptors and returns what it declared, for assertions. */
  private List<InterceptorDefinition> registerAndCollect() {
    RecordingInterceptorRegistry registry = new RecordingInterceptorRegistry();
    plugin.registerInterceptors(registry);
    return registry.getAllDefinitions();
  }

  private static PluginContext context(Map<String, String> config) {
    return RecordingInterceptorRegistry.context("vertx", config);
  }
}
