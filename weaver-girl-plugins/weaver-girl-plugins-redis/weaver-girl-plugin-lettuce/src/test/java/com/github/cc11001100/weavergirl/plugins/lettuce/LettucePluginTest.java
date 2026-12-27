package com.github.cc11001100.weavergirl.plugins.lettuce;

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

class LettucePluginTest {

  private LettucePlugin plugin;

  @BeforeEach
  void setUp() {
    plugin = new LettucePlugin();
  }

  @Test
  void name_returnsLettuce() {
    assertEquals("lettuce", plugin.name());
  }

  @Test
  void init_defaultRegistersBothSpellingsOfTheConnection() {
    plugin.init(context(new HashMap<>()));
    List<InterceptorDefinition> defs = registerAndCollect();
    // One definition for the concrete connection (bySuperClass) and one for the class that declares
    // dispatch itself (exact name). bySuperClass excludes the class it names, so the exact-name
    // definition is the only way the base class's own dispatch is selectable.
    assertEquals(2, defs.size());
    assertEquals(MatchType.SUPER_CLASS, defs.get(0).getPointcut().getClassMatcher().getMatchType());
    assertEquals(MatchType.EXACT_NAME, defs.get(1).getPointcut().getClassMatcher().getMatchType());
    for (InterceptorDefinition def : defs) {
      assertEquals(
          "io.lettuce.core.RedisChannelHandler",
          def.getPointcut().getClassMatcher().getPattern(),
          "the class file is io.lettuce.core.RedisChannelHandler, not a class in its protocol package");
    }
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
    config.put("slowCommandThreshold", "slow");
    plugin.init(context(config));
    assertEquals(2, registerAndCollect().size());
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

  /** Registers the plugin's interceptors and returns what it declared, for assertions. */
  private List<InterceptorDefinition> registerAndCollect() {
    RecordingInterceptorRegistry registry = new RecordingInterceptorRegistry();
    plugin.registerInterceptors(registry);
    return registry.getAllDefinitions();
  }

  private static PluginContext context(Map<String, String> config) {
    return RecordingInterceptorRegistry.context("lettuce", config);
  }
}
