package com.github.cc11001100.weavergirl.plugins.lettuce;

import com.github.cc11001100.weavergirl.api.interceptor.TimingInterceptor;
import com.github.cc11001100.weavergirl.api.plugin.AbstractPlugin;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;

/**
 * Lettuce instrumentation plugin. Times Redis commands dispatched to a connection.
 *
 * <p>{@code io.lettuce.core.RedisChannelHandler} is the class that writes commands onto the Netty
 * channel and {@code dispatch} is the method that hands a command to it. This sits below the
 * synchronous, asynchronous, and reactive command APIs, so one point covers all of them.
 *
 * <p><b>Both spellings are registered on purpose.</b> In Lettuce 6.x the concrete connection
 * ({@code StatefulRedisConnectionImpl}) declares the {@code dispatch} that applications reach, while
 * the abstract {@code RedisChannelHandler} declares the one it delegates to. {@code bySuperClass}
 * excludes the class it names and a subclass is only woven for methods it declares itself, so the
 * subclass spelling alone reaches the concrete connection and the exact-name spelling reaches the
 * base class — together they cover both hops and a future version that moves the override back up.
 *
 * <p>The FQN used to be written {@code io.lettuce.core.protocol.RedisChannelHandler}, which is not
 * a class at all (that package holds the interfaces {@code RedisChannelWriter} and
 * {@code CommandOutput}). The plugin therefore never activated — the runtime's library check looked
 * up a class file that does not exist — and every Lettuce application ran uninstrumented with no
 * warning beyond one INFO line. {@code LettucePluginEndToEndTest} weaves a real connection and
 * requires the callback, so the wrong spelling now fails the build.
 *
 * <p>Configuration:
 *
 * <ul>
 *   <li>{@code slowCommandThreshold} — Slow command threshold in ms (default: 100)
 *   <li>{@code enabled} — Enable/disable (default: true)
 * </ul>
 */
public class LettucePlugin extends AbstractPlugin {

  private long slowCommandThresholdMs = 100;
  private boolean enabled = true;

  private static final String CHANNEL_HANDLER = "io.lettuce.core.RedisChannelHandler";

  @Override
  public String name() {
    return "lettuce";
  }

  @Override
  public String instrumentedLibrary() {
    return "io.lettuce.core.RedisChannelHandler";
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
        new TimingInterceptor(name(), "slow-lettuce", "lettuce-error", slowCommandThresholdMs);

    // A connection that overrides dispatch declares it (StatefulRedisConnectionImpl does), so this
    // half is the one an application's command actually passes through.
    registry.register(
        interceptSubclassOf(CHANNEL_HANDLER)
            .name(name() + "-subclass-" + CHANNEL_HANDLER + "-dispatch")
            .method("dispatch")
            .around(timing::before, timing::after)
            .onException(timing::onException)
            .priority(10)
            .build());

    // The declaring class itself, which bySuperClass excludes by design.
    registry.register(
        intercept(CHANNEL_HANDLER)
            .name(name() + "-declared-" + CHANNEL_HANDLER + "-dispatch")
            .method("dispatch")
            .around(timing::before, timing::after)
            .onException(timing::onException)
            .priority(10)
            .build());
  }
}
