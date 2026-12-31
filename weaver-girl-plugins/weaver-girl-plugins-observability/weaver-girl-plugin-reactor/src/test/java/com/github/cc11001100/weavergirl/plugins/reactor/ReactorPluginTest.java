package com.github.cc11001100.weavergirl.plugins.reactor;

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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReactorPluginTest {

  private ReactorPlugin plugin;

  @BeforeEach
  void setUp() {
    plugin = new ReactorPlugin();
  }

  @Test
  void name_returnsReactor() {
    assertEquals("reactor", plugin.name());
  }

  @Test
  void init_defaultRegistersTheConnectorAdapter() {
    plugin.init(context(new HashMap<>()));
    List<InterceptorDefinition> defs = registerAndCollect();
    // Two timing hooks (subscribe|onAssembly for Flux and Mono) plus four context hooks.
    assertEquals(6, defs.size());
    assertEquals(MatchType.SUPER_CLASS, defs.get(0).getPointcut().getClassMatcher().getMatchType());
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
    assertEquals(6, registerAndCollect().size());
  }

  @Test
  void init_propagateContextFalse_registersOnlyTimingHooks() {
    Map<String, String> config = new HashMap<>();
    config.put("propagateContext", "false");
    plugin.init(context(config));
    assertEquals(2, registerAndCollect().size());
  }

  @Test
  void contextHooks_areArgumentRewriteOnNameAndSuperClass() {
    plugin.init(context(new HashMap<>()));
    List<InterceptorDefinition> defs = registerAndCollect();

    InterceptorDefinition fluxEntry = defs.get(2);
    InterceptorDefinition monoEntry = defs.get(3);
    InterceptorDefinition fluxOperator = defs.get(4);
    InterceptorDefinition monoOperator = defs.get(5);

    assertEquals(MatchType.EXACT_NAME, fluxEntry.getPointcut().getClassMatcher().getMatchType());
    assertEquals(MatchType.EXACT_NAME, monoEntry.getPointcut().getClassMatcher().getMatchType());
    assertEquals(
        MatchType.SUPER_CLASS, fluxOperator.getPointcut().getClassMatcher().getMatchType());
    assertEquals(
        MatchType.SUPER_CLASS, monoOperator.getPointcut().getClassMatcher().getMatchType());

    for (InterceptorDefinition def : new InterceptorDefinition[] {
      fluxEntry, monoEntry, fluxOperator, monoOperator
    }) {
      assertEquals(
          InterceptorDefinition.AdviceMode.ARGUMENT_REWRITE,
          def.getAdviceMode(),
          def.getName() + " must rewrite the subscriber argument");
      assertEquals(-100, def.getPriority());
    }
  }

  @Test
  void contextInterceptor_plainSubscriberIsLeftAlone() {
    plugin.init(context(new HashMap<>()));
    Object subscriber = new Object();
    MethodInvocation invocation =
        new MethodInvocation(String.class, "subscribe", "target", new Object[] {subscriber});

    assertDoesNotThrow(() -> contextInterceptor().getInterceptor().before(invocation));
    // String.class is not a Reactor class, so CoreSubscriber cannot be resolved from its
    // loader and the argument is untouched.
    assertEquals(subscriber, invocation.getArgument(0));
  }

  @Test
  void contextInterceptor_nullArgumentIsIgnored() {
    plugin.init(context(new HashMap<>()));
    MethodInvocation invocation =
        new MethodInvocation(String.class, "subscribe", "target", new Object[] {null});

    assertDoesNotThrow(() -> contextInterceptor().getInterceptor().before(invocation));
    assertNull(invocation.getArgument(0));
  }

  @Test
  void contextInterceptor_zeroArgumentsIsIgnored() {
    plugin.init(context(new HashMap<>()));
    MethodInvocation invocation =
        new MethodInvocation(String.class, "subscribe", "target", new Object[] {});

    assertDoesNotThrow(() -> contextInterceptor().getInterceptor().before(invocation));
    assertFalse(invocation.isReturnOverridden());
  }

  @Test
  void interceptor_requestCycleAndException_doNotThrow() {
    plugin.init(context(new HashMap<>()));
    InterceptorDefinition def = registerAndCollect().get(0);

    MethodInvocation request = new MethodInvocation(String.class, "subscribe", "target", new Object[] {});
    assertDoesNotThrow(
        () -> {
          def.getInterceptor().before(request);
          def.getInterceptor().after(request);
        });

    MethodInvocation failing = new MethodInvocation(String.class, "subscribe", "target", null);
    failing.setThrowable(new RuntimeException("connector closed"));
    assertDoesNotThrow(() -> def.getInterceptor().onException(failing));
  }

  private InterceptorDefinition contextInterceptor() {
    for (InterceptorDefinition def : registerAndCollect()) {
      if (def.getAdviceMode() == InterceptorDefinition.AdviceMode.ARGUMENT_REWRITE) {
        return def;
      }
    }
    throw new AssertionError("no ARGUMENT_REWRITE hook registered");
  }

  /** Registers the plugin's interceptors and returns what it declared, for assertions. */
  private List<InterceptorDefinition> registerAndCollect() {
    RecordingInterceptorRegistry registry = new RecordingInterceptorRegistry();
    plugin.registerInterceptors(registry);
    return registry.getAllDefinitions();
  }

  private static PluginContext context(Map<String, String> config) {
    return RecordingInterceptorRegistry.context("reactor", config);
  }
}
