package com.github.cc11001100.weavergirl.runtime.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.ai.llm.LlmRateLimiter;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The capability configuration's new halves: the rate cap and breaker keys, and the declarative
 * rule pack that replaces the generic deterministic floor.
 */
class AiCapabilityConfigTest {

  @Test
  void withoutRateKeysNoLimiterIsBuilt() {
    assertNull(AiCapabilityConfig.rateLimiter(context()));
  }

  @Test
  void theRateCapIsBuiltFromItsKeys() {
    LlmRateLimiter limiter =
        AiCapabilityConfig.rateLimiter(context("aiRateLimit", "5", "aiRateWindowMs", "2000"));
    assertNotNull(limiter);
    assertTrue(limiter.describe().contains("permits=5/2000ms"), limiter.describe());
    assertTrue(limiter.tryAcquire());
  }

  @Test
  void aTokenBudgetAloneIsEnoughToBuildALimiter() {
    LlmRateLimiter budget =
        AiCapabilityConfig.rateLimiter(context("aiTokenBudget", "5000"));
    assertNotNull(budget);
    assertTrue(budget.describe().contains("tokens=0/5000"), budget.describe());
  }

  @Test
  void theBreakerAloneIsEnoughToBuildALimiter() {
    LlmRateLimiter breaker =
        AiCapabilityConfig.rateLimiter(context("aiBreakerFailures", "2"));
    assertNotNull(breaker);
    assertTrue(breaker.describe().contains("permits=unlimited"), breaker.describe());
  }

  @Test
  void aRulePackIsParsedOrNullWhenAbsent() {
    assertNull(AiCapabilityConfig.ruleSet(context()));
    assertNull(AiCapabilityConfig.ruleSet(context("aiRuleSet", "  ")));
    assertNotNull(
        AiCapabilityConfig.ruleSet(
            context(
                "aiRuleSet",
                "{\"name\":\"pack\",\"confirmedAt\":0.5,\"rules\":["
                    + "{\"weight\":0.6,\"signal\":\"k\",\"equals\":true}]}")));
  }

  @Test
  void aMalformedRulePackIsRefusedAtReadTime() {
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class,
        () -> AiCapabilityConfig.ruleSet(context("aiRuleSet", "not a rule set")));
  }

  // ===== helpers =====

  private static PluginContext context(String... keysAndValues) {
    final Map<String, String> config = new LinkedHashMap<>();
    for (int i = 0; i + 1 < keysAndValues.length; i += 2) {
      config.put(keysAndValues[i], keysAndValues[i + 1]);
    }
    return new PluginContext() {
      @Override
      public String getPluginName() {
        return "ai-control";
      }

      @Override
      public InterceptorRegistry getRegistry() {
        return null;
      }

      @Override
      public String getConfig(String key) {
        return config.get(key);
      }

      @Override
      public String getConfig(String key, String defaultValue) {
        String value = config.get(key);
        return value != null ? value : defaultValue;
      }

      @Override
      public Map<String, String> getAllConfig() {
        return new LinkedHashMap<>(config);
      }
    };
  }
}
