package com.github.cc11001100.weavergirl.plugins.jedis;

import com.github.cc11001100.weavergirl.api.interceptor.TimingInterceptor;
import com.github.cc11001100.weavergirl.api.plugin.AbstractPlugin;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;

/**
 * Jedis instrumentation plugin. Times Redis commands sent over a connection.
 *
 * <p>{@code redis.clients.jedis.Connection} is the class that writes a command to the socket
 * ({@code sendCommand}), and {@code BinaryClient.extend Connection} is the subtype every command
 * actually calls through ({@code Client extends BinaryClient}). This sits below the command methods,
 * so one point covers get, set, and every other command.
 *
 * <p><b>Both spellings are registered.</b> {@code bySuperClass} excludes the class it names and a
 * subclass is only woven for methods it declares itself, while {@code sendCommand} is declared on
 * {@code Connection} itself — the one class {@code bySuperClass} skips. The exact-name definition
 * selects {@code Connection}'s own {@code sendCommand}, the subclass definition selects any
 * implementation that overrides it, and together they cover a call made either way. This is the same
 * declaring-class blind spot that stopped the Caffeine plugin publishing from a real cache.
 *
 * <p>Configuration:
 *
 * <ul>
 *   <li>{@code slowCommandThreshold} — Slow command threshold in ms (default: 100)
 *   <li>{@code enabled} — Enable/disable (default: true)
 * </ul>
 */
public class JedisPlugin extends AbstractPlugin {

  private long slowCommandThresholdMs = 100;
  private boolean enabled = true;

  private static final String CONNECTION = "redis.clients.jedis.Connection";

  @Override
  public String name() {
    return "jedis";
  }

  @Override
  public String instrumentedLibrary() {
    return "redis.clients.jedis.Connection";
  }

  @Override
  public void init(PluginContext context) {
    slowCommandThresholdMs = context.getConfigLong("slowCommandThreshold", 100);
    enabled = context.getConfigBoolean("enabled", true);
  }

  @Override
  public void registerInterceptors(InterceptorRegistry registry) {
    if (!enabled) return;

    TimingInterceptor timing =
        new TimingInterceptor(name(), "slow-jedis", "jedis-error", slowCommandThresholdMs);

    registry.register(
        intercept(CONNECTION)
            .name(name() + "-declared-" + CONNECTION + "-sendCommand")
            .method("sendCommand")
            .around(timing::before, timing::after)
            .onException(timing::onException)
            .priority(10)
            .build());

    registry.register(
        interceptSubclassOf(CONNECTION)
            .name(name() + "-subclass-" + CONNECTION + "-sendCommand")
            .method("sendCommand")
            .around(timing::before, timing::after)
            .onException(timing::onException)
            .priority(10)
            .build());
  }
}
