package com.github.cc11001100.weavergirl.plugins.caffeine;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.TimingInterceptor;
import com.github.cc11001100.weavergirl.api.plugin.AbstractPlugin;
import com.github.cc11001100.weavergirl.api.plugin.AbstractPlugin.InterceptorDefinitionBuilder;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Caffeine cache instrumentation plugin. Times the loads that miss the cache, which is where a cache
 * hides a slow computation, and reports loads that run longer than the threshold.
 *
 * <p>{@code BoundedLocalCache} is the implementation behind every size- or time-bounded cache, and
 * {@code computeIfAbsent} is the method both {@code Cache.get(key, mappingFunction)} and {@code
 * LoadingCache.get(key)} delegate to. Unbounded caches extend {@code UnboundedLocalCache}, so both
 * are covered by superclass matching.
 *
 * <p>Configuration:
 *
 * <ul>
 *   <li>{@code slowLoadThreshold} — Slow load threshold in ms (default: 100)
 *   <li>{@code enabled} — Enable/disable (default: true)
 * </ul>
 */
public class CaffeinePlugin extends AbstractPlugin {

  private static final Logger log = LoggerFactory.getLogger(CaffeinePlugin.class);

  private long slowLoadThresholdMs = 100;
  private boolean enabled = true;

  private static final String BOUNDED = "com.github.benmanes.caffeine.cache.BoundedLocalCache";
  private static final String UNBOUNDED = "com.github.benmanes.caffeine.cache.UnboundedLocalCache";

  private static final String LOAD_METHODS = "computeIfAbsent|get";

  @Override
  public String name() {
    return "caffeine";
  }

  @Override
  public String instrumentedLibrary() {
    return "com.github.benmanes.caffeine.cache.BoundedLocalCache";
  }

  @Override
  public void init(PluginContext context) {
    slowLoadThresholdMs = context.getConfigLong("slowLoadThreshold", 100);
    enabled = context.getConfigBoolean("enabled", true);
  }

  @Override
  public void registerInterceptors(InterceptorRegistry registry) {
    if (!enabled) return;

    Interceptor loadInterceptor = timingInterceptor();

    // The load methods are declared on BoundedLocalCache / UnboundedLocalCache themselves, and the
    // generated cache classes (SSMSA, SMS, ...) merely inherit them. bySuperClass excludes the class
    // it names and a subclass is woven only for methods it declares itself, so the subclass spelling
    // alone never reached a call. Name the declaring classes exactly, and keep the subclass
    // spelling for an implementation that overrides a load method in its own body.
    register(registry, BOUNDED, loadInterceptor, true);
    register(registry, BOUNDED, loadInterceptor, false);
    register(registry, UNBOUNDED, loadInterceptor, true);
    register(registry, UNBOUNDED, loadInterceptor, false);
  }

  private void register(
      InterceptorRegistry registry, String className, Interceptor loadInterceptor, boolean subclass) {
    InterceptorDefinitionBuilder builder =
        subclass ? interceptSubclassOf(className) : intercept(className);
    builder
        .name(subclass ? name() + "-subclass-" + className + "-" + LOAD_METHODS
                        : name() + "-declared-" + className + "-" + LOAD_METHODS)
        .methodPattern(LOAD_METHODS)
        .around(loadInterceptor::before, loadInterceptor::after)
        .onException(loadInterceptor::onException)
        .priority(10);
    registry.register(builder.build());
  }

  private Interceptor timingInterceptor() {
    return TimingInterceptor.builder(name(), "slow-caffeine", "caffeine-error", slowLoadThresholdMs)
        .slowLog(
            (inv, elapsedMs) ->
                log.warn(
                    "[SLOW-CAFFEINE] {}.{} took {}ms",
                    inv.getTargetClass().getSimpleName(),
                    inv.getMethodName(),
                    elapsedMs))
        .errorLog(
            (inv, thrown) ->
                log.warn(
                    "[CAFFEINE-ERROR] {}.{} threw: {}",
                    inv.getTargetClass().getSimpleName(),
                    inv.getMethodName(),
                    thrown != null ? thrown.getMessage() : "unknown"))
        .build();
  }
}
