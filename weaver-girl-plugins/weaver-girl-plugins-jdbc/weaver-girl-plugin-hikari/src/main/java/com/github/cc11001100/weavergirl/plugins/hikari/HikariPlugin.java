package com.github.cc11001100.weavergirl.plugins.hikari;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher;
import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.plugin.AbstractPlugin;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * HikariCP connection pool instrumentation plugin.
 *
 * <p>Monitors connection pool behavior:
 *
 * <ul>
 *   <li>Connection acquisition time and timeout detection
 *   <li>Connection leak detection (configurable threshold)
 *   <li>Pool size changes
 *   <li>Connection creation and eviction events
 * </ul>
 *
 * <p>Configuration:
 *
 * <ul>
 *   <li>{@code leakThresholdMs} — Connection leak threshold in ms (default: 30000)
 *   <li>{@code trackAcquisition} — Track acquisition time (default: true)
 *   <li>{@code enabled} — Enable/disable (default: true)
 * </ul>
 *
 * @since 1.2.0
 */
public class HikariPlugin extends AbstractPlugin {

  private static final Logger log = LoggerFactory.getLogger(HikariPlugin.class);

  private static final String HIKARI_POOL = "com.zaxxer.hikari.pool.HikariPool";
  private static final String PROXY_CONNECTION = "com.zaxxer.hikari.pool.ProxyConnection";

  private long leakThresholdMs = 30000;
  private boolean trackAcquisition = true;

  @Override
  public String name() {
    return "hikari";
  }

  @Override
  public String instrumentedLibrary() {
    return HIKARI_POOL;
  }

  @Override
  public void init(PluginContext context) {
    leakThresholdMs = context.getConfigLong("leakThresholdMs", 30000L);
    trackAcquisition = context.getConfigBoolean("trackAcquisition", true);
    log.info(
        "[hikari] Initialized: leakThreshold={}ms, trackAcquisition={}",
        leakThresholdMs,
        trackAcquisition);
  }

  /**
   * {@code HikariPool} and {@code ProxyConnection} are the classes that declare the target methods,
   * so each is named exactly and separately from the subclass matcher.
   *
   * <p>{@code bySuperClass} deliberately excludes the class it names, and a subclass is woven only
   * for methods it declares itself. {@code getConnection} lives on the final {@code HikariPool}
   * (no subclass exists), and {@code close} lives on {@code ProxyConnection} while {@code
   * HikariProxyConnection} merely inherits it. Matching subclasses alone therefore wove neither, and
   * the pool reported nothing on a real HikariCP datasource. Both spellings are kept: the exact name
   * covers the declaring class, the superclass matcher covers an implementation that overrides one
   * of these methods in its own body.
   */
  @Override
  public void registerInterceptors(InterceptorRegistry registry) {
    registerAcquire(registry, "hikari-pool-acquire", ClassMatcher.bySuperClass(HIKARI_POOL));
    registerAcquire(registry, "hikari-pool-acquire-declared", ClassMatcher.byName(HIKARI_POOL));
    registerClose(
        registry, "hikari-connection-close", ClassMatcher.bySuperClass(PROXY_CONNECTION));
    registerClose(
        registry, "hikari-connection-close-declared", ClassMatcher.byName(PROXY_CONNECTION));

    log.info("[hikari] Registered {} interceptors", 4);
  }

  private void registerAcquire(
      InterceptorRegistry registry, String definitionName, ClassMatcher poolMatcher) {
    registry.register(
        new InterceptorDefinition(
            definitionName,
            new Pointcut(poolMatcher, MethodMatcher.byName("getConnection")),
            new ConnectionAcquireInterceptor(),
            0));
  }

  private void registerClose(
      InterceptorRegistry registry, String definitionName, ClassMatcher connectionMatcher) {
    registry.register(
        new InterceptorDefinition(
            definitionName,
            new Pointcut(connectionMatcher, MethodMatcher.byName("close")),
            new ConnectionCloseInterceptor(),
            0));
  }

  /** Intercepts connection acquisition to track timing and detect timeouts. */
  private class ConnectionAcquireInterceptor implements Interceptor {
    private final ThreadLocal<Long> acquireStart = new ThreadLocal<>();

    @Override
    public void before(MethodInvocation invocation) {
      acquireStart.set(System.nanoTime());
    }

    @Override
    public void after(MethodInvocation invocation) {
      Long start = acquireStart.get();
      acquireStart.remove();
      if (start == null) return;

      long elapsedMs = (System.nanoTime() - start) / 1_000_000;

      if (trackAcquisition) {
        InterceptorEvent event =
            InterceptorEvent.builder()
                .type("pool-acquire")
                .plugin(name())
                .className(invocation.getTargetClass().getName())
                .methodName("getConnection")
                .durationMs(elapsedMs)
                .attribute("pool", invocation.getTarget().getClass().getSimpleName())
                .build();
        InterceptorEventPublisher.getInstance().publish(event);
      }

      if (elapsedMs > leakThresholdMs) {
        log.warn(
            "[hikari] Slow connection acquisition: {}ms (threshold={}ms)",
            elapsedMs,
            leakThresholdMs);
      }
    }

    @Override
    public void onException(MethodInvocation invocation) {
      acquireStart.remove();
      InterceptorEvent event =
          InterceptorEvent.builder()
              .type("pool-acquire-error")
              .plugin(name())
              .className(invocation.getTargetClass().getName())
              .methodName("getConnection")
              .attribute("error", "connection acquisition failed")
              .build();
      InterceptorEventPublisher.getInstance().publish(event);
    }
  }

  /** Intercepts connection close to detect potential leaks. */
  private class ConnectionCloseInterceptor implements Interceptor {
    @Override
    public void before(MethodInvocation invocation) {
      // Track connection lifecycle
    }

    @Override
    public void after(MethodInvocation invocation) {
      InterceptorEvent event =
          InterceptorEvent.builder()
              .type("connection-close")
              .plugin(name())
              .className(invocation.getTargetClass().getName())
              .methodName("close")
              .build();
      InterceptorEventPublisher.getInstance().publish(event);
    }

    @Override
    public void onException(MethodInvocation invocation) {
      log.debug("[hikari] Exception during connection close");
    }
  }
}
