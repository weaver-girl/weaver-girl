package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.plugins.caffeine.CaffeinePlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.junit.jupiter.api.Test;

/**
 * The Caffeine plugin, exercised against a real cache.
 *
 * <p>The defect this locks down: {@code get} and {@code computeIfAbsent} are declared on {@code
 * BoundedLocalCache} / {@code UnboundedLocalCache} themselves, while the cache an application
 * actually holds is a generated subclass ({@code SSMSA}, {@code SMS}, …) that only inherits them.
 * The plugin matched {@code bySuperClass} alone, which excludes the declaring class and finds no
 * declared method on the subclass, so a real cache published nothing. The definitions that fire
 * here are matched by the declaring class's exact name.
 */
class CaffeinePluginEndToEndTest extends HarnessSupport {

  @Test
  void aCacheMissThatLoadsPublishesSlowCaffeine() throws Exception {
    Class<?> bounded = Class.forName("com.github.benmanes.caffeine.cache.BoundedLocalCache");
    Class<?> unbounded = Class.forName("com.github.benmanes.caffeine.cache.UnboundedLocalCache");

    try (PluginTestHarness harness =
        harness().config("caffeine", "slowLoadThreshold", "0").install(new CaffeinePlugin())) {
      assertTrue(harness.isActive("caffeine"), "Caffeine is on the test class path");
      harness.weave(bounded, unbounded);

      Cache<String, String> cache = Caffeine.newBuilder().maximumSize(10).build();
      cache.put("present", "v");
      assertEquals("v", cache.getIfPresent("present"));
      cache.get("missing", key -> "loaded");

      InterceptorEvent load = event("caffeine", "slow-caffeine");
      assertNotNull(load, "a bounded cache load must publish slow-caffeine\n" + record());
      assertEquals("computeIfAbsent", load.getMethodName());
      assertEquals("BoundedLocalCache", load.getClassName());
    }
  }

  @Test
  void anUnboundedCachePublishesOnItsOwnClass() throws Exception {
    // UnboundedLocalCache is final and declares the load methods itself, so it is the half of the
    // plugin that was already reachable; keeping it green makes the bounded fix above a change in
    // the same test class rather than a regression somewhere else.

    Class<?> unbounded = Class.forName("com.github.benmanes.caffeine.cache.UnboundedLocalCache");

    try (PluginTestHarness harness =
        harness().config("caffeine", "slowLoadThreshold", "0").install(new CaffeinePlugin())) {
      harness.weave(unbounded);

      Cache<String, String> cache = Caffeine.newBuilder().build();
      cache.get("missing", key -> "loaded");

      InterceptorEvent load = event("caffeine", "slow-caffeine");
      assertNotNull(load, "an unbounded cache load must publish slow-caffeine\n" + record());
      assertEquals("UnboundedLocalCache", load.getClassName());
    }
  }

  @Test
  void aThrowingLoaderIsReportedAsAnError() throws Exception {
    Class<?> bounded = Class.forName("com.github.benmanes.caffeine.cache.BoundedLocalCache");

    try (PluginTestHarness harness = harness().install(new CaffeinePlugin())) {
      harness.weave(bounded);

      Cache<String, String> cache = Caffeine.newBuilder().maximumSize(10).build();
      try {
        cache.get(
            "missing",
            key -> {
              throw new IllegalStateException("loader failed");
            });
      } catch (RuntimeException expected) {
        // Caffeine wraps the loader failure; the event is what this test is about.
      }

      assertNotNull(
          event("caffeine", "caffeine-error"),
          "a failing loader must publish caffeine-error\n" + record());
    }
  }
}
