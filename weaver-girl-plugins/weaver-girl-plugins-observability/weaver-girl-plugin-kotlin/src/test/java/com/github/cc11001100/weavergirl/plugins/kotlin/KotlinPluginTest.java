package com.github.cc11001100.weavergirl.plugins.kotlin;

import com.github.cc11001100.weavergirl.api.context.ContextRunnable;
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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KotlinPluginTest {

  private KotlinPlugin plugin;

  @BeforeEach
  void setUp() {
    plugin = new KotlinPlugin();
  }

  @Test
  void name_returnsKotlin() {
    assertEquals("kotlin", plugin.name());
  }

  @Test
  void init_defaultRegistersDispatcherFlowAndContext() {
    plugin.init(context(new HashMap<>()));
    List<InterceptorDefinition> defs = registerAndCollect();
    assertEquals(3, defs.size());
    assertEquals(MatchType.SUPER_CLASS, defs.get(0).getPointcut().getClassMatcher().getMatchType());
    assertEquals("dispatch", defs.get(0).getPointcut().getMethodMatcher().getPattern());
    assertEquals(MatchType.INTERFACE, defs.get(1).getPointcut().getClassMatcher().getMatchType());
    assertEquals("collect", defs.get(1).getPointcut().getMethodMatcher().getPattern());

    InterceptorDefinition context = defs.get(2);
    assertEquals(MatchType.SUPER_CLASS, context.getPointcut().getClassMatcher().getMatchType());
    assertEquals(
        InterceptorDefinition.AdviceMode.ARGUMENT_REWRITE,
        context.getAdviceMode(),
        "the context hook must rewrite the Runnable argument");
    assertEquals(-100, context.getPriority());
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
    config.put("slowDispatchThreshold", "slow");
    plugin.init(context(config));
    assertEquals(3, registerAndCollect().size());
  }

  @Test
  void init_propagateContextFalse_skipsTheRewriteHook() {
    Map<String, String> config = new HashMap<>();
    config.put("propagateContext", "false");
    plugin.init(context(config));
    List<InterceptorDefinition> defs = registerAndCollect();
    assertEquals(2, defs.size());
    for (InterceptorDefinition def : defs) {
      assertEquals(InterceptorDefinition.AdviceMode.STANDARD, def.getAdviceMode());
    }
  }

  @Test
  void contextInterceptor_wrapsTheRunnableArgument() {
    plugin.init(context(new HashMap<>()));
    Runnable original = () -> {};
    MethodInvocation invocation =
        new MethodInvocation(PlainTarget.class, "dispatch", "target", new Object[] {null, original});

    assertDoesNotThrow(() -> contextHook().getInterceptor().before(invocation));

    Object rewritten = invocation.getArgument(1);
    assertEquals(
        ContextRunnable.class.getName(),
        rewritten.getClass().getName(),
        "a dispatched Runnable must be replaced by a ContextRunnable");
    assertTrue(rewritten instanceof Runnable);
  }

  @Test
  void contextInterceptor_keepsAnAlreadyWrappedRunnable() {
    plugin.init(context(new HashMap<>()));
    Runnable alreadyWrapped = com.github.cc11001100.weavergirl.api.context.ContextPropagators.wrap(() -> {});
    MethodInvocation invocation =
        new MethodInvocation(PlainTarget.class, "dispatch", "target", new Object[] {null, alreadyWrapped});

    assertDoesNotThrow(() -> contextHook().getInterceptor().before(invocation));
    assertSame(alreadyWrapped, invocation.getArgument(1));
  }

  @Test
  void contextInterceptor_ignoresNonRunnableAndShortArgumentLists() {
    plugin.init(context(new HashMap<>()));
    Object notARunnable = "not-a-runnable";
    MethodInvocation invocation =
        new MethodInvocation(PlainTarget.class, "dispatch", "target", new Object[] {null, notARunnable});
    assertDoesNotThrow(() -> contextHook().getInterceptor().before(invocation));
    assertSame(notARunnable, invocation.getArgument(1));

    MethodInvocation tooFew =
        new MethodInvocation(PlainTarget.class, "dispatch", "target", new Object[] {null});
    assertDoesNotThrow(() -> contextHook().getInterceptor().before(tooFew));
    assertFalse(tooFew.isReturnOverridden());
  }

  @Test
  void excludedDispatcherNames_areUnconfinedAndMissingMain() {
    assertTrue(CoroutineContextPropagationInterceptor.isExcludedName("kotlinx.coroutines.Unconfined"));
    assertTrue(
        CoroutineContextPropagationInterceptor.isExcludedName(
            "kotlinx.coroutines.internal.MissingMainCoroutineDispatcher"));
    assertFalse(
        CoroutineContextPropagationInterceptor.isExcludedName(
            "kotlinx.coroutines.scheduling.CoroutineScheduler"));
  }

  @Test
  void isExcludedTarget_plainClassIsNotExcluded() {
    assertFalse(CoroutineContextPropagationInterceptor.isExcludedTarget(PlainTarget.class));
  }

  @Test
  void interceptor_requestCycleAndException_doNotThrow() {
    plugin.init(context(new HashMap<>()));
    InterceptorDefinition def = registerAndCollect().get(0);

    MethodInvocation request = new MethodInvocation(String.class, "dispatch", "target", new Object[] {});
    assertDoesNotThrow(
        () -> {
          def.getInterceptor().before(request);
          def.getInterceptor().after(request);
        });

    MethodInvocation failing = new MethodInvocation(String.class, "dispatch", "target", null);
    failing.setThrowable(new RuntimeException("connector closed"));
    assertDoesNotThrow(() -> def.getInterceptor().onException(failing));
  }

  private InterceptorDefinition contextHook() {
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
    return RecordingInterceptorRegistry.context("kotlin", config);
  }

  /** A class that is not a coroutine dispatcher; stands in for the target of a call. */
  static final class PlainTarget {}
}
