package com.github.cc11001100.weavergirl.plugins.vertx;

import com.github.cc11001100.weavergirl.api.interceptor.TimingInterceptor;
import com.github.cc11001100.weavergirl.api.plugin.AbstractPlugin;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;

/**
 * Vert.x instrumentation plugin. Times outbound HTTP request transmission and web route dispatch.
 *
 * <p><b>What is actually woven.</b> {@code HttpClientRequest} is an interface, and its eight
 * {@code send(...)} overloads are <em>default</em> methods declared on it. The engine weaves
 * concrete methods <em>declared</em> by a class it selects — an interface's own default body is
 * never rewritten, because a caller that invokes it through the interface dispatches by vtable to
 * the interface's method, and the implementing class ({@code HttpClientRequestImpl}) declares
 * {@code sendHead()} and the {@code end(...)} overloads instead of an override of {@code send}.
 * So the send path is matched on the implementation's own declared methods:
 *
 * <ul>
 *   <li>{@code sendHead()}/{@code sendHead(Handler)} — the method every {@code send} default
 *       overload reaches first (it flushes the head and starts the exchange)
 *   <li>{@code end(...)} — the method every body-carrying {@code send} overload reaches last
 * </ul>
 *
 * <p>Both are matched twice: once by the implementation's exact name (the class that declares
 * them) and once by {@code implement(HttpClientRequest)} so an alternative implementation that
 * overrides them is also covered. The two definitions select the same methods on the standard
 * implementation; the engine plans one hook per distinct method, so this is coverage, not
 * double counting.
 *
 * <p>{@code RoutingContext.next()} advances a web request to the next route handler. That type
 * lives in {@code vertx-web}, which an application may not have; the definition is registered only
 * when the class can be seen, so a core-only application still gets the request half instead of
 * the plugin being switched off by a library it never had.
 *
 * <p>Configuration:
 *
 * <ul>
 *   <li>{@code slowRequestThreshold} — Slow request threshold in ms (default: 500)
 *   <li>{@code enabled} — Enable/disable (default: true)
 * </ul>
 */
public class VertxPlugin extends AbstractPlugin {

  private long slowRequestThresholdMs = 500;
  private boolean enabled = true;

  /** Kept from {@code init} so registration can probe for the optional vertx-web half. */
  private PluginContext pluginContext;

  private static final String HTTP_REQUEST = "io.vertx.core.http.HttpClientRequest";
  private static final String HTTP_REQUEST_IMPL = "io.vertx.core.http.impl.HttpClientRequestImpl";
  private static final String ROUTING_CONTEXT = "io.vertx.ext.web.RoutingContext";

  @Override
  public String name() {
    return "vertx";
  }

  @Override
  public String[] instrumentedLibraries() {
    // Activated when either half of the plugin has a library to instrument: vertx-core supplies
    // the outbound request, vertx-web supplies the route context.
    return new String[] {HTTP_REQUEST, ROUTING_CONTEXT};
  }

  @Override
  public void init(PluginContext context) {
    pluginContext = context;
    slowRequestThresholdMs = context.getConfigLong("slowRequestThreshold", 500);
    enabled = context.getConfigBoolean("enabled", true);
  }

  @Override
  public void registerInterceptors(InterceptorRegistry registry) {
    if (!enabled) return;

    TimingInterceptor timing =
        new TimingInterceptor(name(), "slow-vertx", "vertx-error", slowRequestThresholdMs);

    // The implementation that declares sendHead/end. bySuperClass would exclude the very class
    // that declares them, which is the Caffeine/Jedis declaring-class blind spot; the exact name
    // is what selects the declaring class.
    registry.register(
        intercept(HTTP_REQUEST_IMPL)
            .name(name() + "-declared-" + HTTP_REQUEST_IMPL)
            .methodPattern("sendHead|end")
            .around(timing::before, timing::after)
            .onException(timing::onException)
            .priority(10)
            .build());

    // Any other implementation of the interface that overrides the same methods.
    registry.register(
        interceptImplementing(HTTP_REQUEST)
            .name(name() + "-implementing-" + HTTP_REQUEST)
            .methodPattern("sendHead|end")
            .around(timing::before, timing::after)
            .onException(timing::onException)
            .priority(10)
            .build());

    if (routingContextVisible()) {
      registry.register(
          interceptImplementing(ROUTING_CONTEXT)
              .name(name() + "-implementing-" + ROUTING_CONTEXT)
              .method("next")
              .around(timing::before, timing::after)
              .onException(timing::onException)
              .priority(10)
              .build());
    }
  }

  /**
   * Whether the optional vertx-web route context can be seen from this plugin.
   *
   * <p>Checked against the plugin's own loader, whose parent chain includes the application loader;
   * presence is decided from the class file being visible, so probing never defines the type.
   */
  private boolean routingContextVisible() {
    if (pluginContext == null) {
      return true;
    }
    try {
      return pluginContext.classPresent(getClass().getClassLoader(), ROUTING_CONTEXT);
    } catch (RuntimeException probeFailure) {
      return true;
    }
  }

  // Expose for testing
  long getSlowRequestThresholdMs() {
    return slowRequestThresholdMs;
  }

  boolean isEnabled() {
    return enabled;
  }
}
