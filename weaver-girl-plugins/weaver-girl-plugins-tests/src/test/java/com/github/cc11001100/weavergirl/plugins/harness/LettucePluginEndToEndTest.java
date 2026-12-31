package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.plugins.lettuce.LettucePlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import io.lettuce.core.RedisChannelWriter;
import io.lettuce.core.StatefulRedisConnectionImpl;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;
import io.lettuce.core.output.StatusOutput;
import io.lettuce.core.protocol.Command;
import io.lettuce.core.protocol.CommandType;
import io.lettuce.core.protocol.ConnectionFacade;
import io.lettuce.core.protocol.PushHandler;
import io.lettuce.core.protocol.RedisCommand;
import io.lettuce.core.resource.ClientResources;
import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The Lettuce plugin, exercised against a real {@code StatefulRedisConnectionImpl}.
 *
 * <p>The defect this locks down is an FQN that named nothing: the plugin used to say
 * {@code io.lettuce.core.protocol.RedisChannelHandler}, which does not exist (that package holds
 * the {@code RedisChannelWriter} interface and {@code CommandArgs}). The runtime's library check
 * resolves the class file as a resource, found none, left the plugin inactive, and a Lettuce
 * application ran uninstrumented with one INFO line. With the correct
 * {@code io.lettuce.core.RedisChannelHandler}, the connection classes are selectable, and this
 * test creates the concrete connection and dispatches a command through it.
 *
 * <p>The connection needs a {@link RedisChannelWriter}, which would normally be the Netty channel
 * at the end of a real socket. It is supplied here as a fake that records commands and hands back
 * the same command — dispatch is what the plugin times, and it happens before the writer's output
 * is involved, so no Redis server is needed.
 *
 * <p>The negative control puts the same dispatch above a threshold it cannot reach and requires no
 * {@code slow-lettuce}, so a plugin that published unconditionally would not pass.
 *
 * <p>The other defect this locks down is in the shared {@code TimingInterceptor}: one instance
 * serves every join point, so a call that crosses two woven hops (the connection's dispatch
 * delegating to the base class's) had the inner hop overwrite and clear the outer hop's start time.
 * The outer hop — the one the application actually made — published nothing while the inner one
 * appeared, which reads exactly like "the plugin does not see the connection".
 */
class LettucePluginEndToEndTest extends HarnessSupport {

  @Test
  void aRealConnectionDispatchPublishesSlowLettuce() throws Exception {
    try (PluginTestHarness harness =
        harness().config("lettuce", "slowCommandThreshold", "0").install(new LettucePlugin())) {
      assertTrue(
          harness.isActive("lettuce"),
          "lettuce-core is on the test class path; the plugin's library check used to name a "
              + "class that does not exist");
      harness.weave(StatefulRedisConnectionImpl.class);
      ClientResources resources = ClientResources.create();
      RecordingRedisChannelWriter writer = new RecordingRedisChannelWriter(resources);
      try {
        StatefulRedisConnectionImpl<String, String> connection =
            new StatefulRedisConnectionImpl<String, String>(
                writer, NoPushHandler.INSTANCE, StringCodec.UTF8, Duration.ofSeconds(5));
        connection.dispatch(ping());
        assertEquals(1, writer.written.get());
      } finally {
        resources.shutdown().awaitUninterruptibly(2000, TimeUnit.MILLISECONDS);
      }

      // The connection's own dispatch and the base class's dispatch both pass through: the impl
      // declares one and the base declares the other, and the plugin registers a definition for
      // each. What matters here is that the concrete connection's own body is woven — a plugin
      // that only matched the base would time the inner call and never the one the application
      // makes. This also locks down the shared TimingInterceptor's per-hop timers: with one start
      // slot the inner hop cleared the outer hop's timer and the connection's own dispatch was
      // silently absent from the stream even though its body was woven.
      InterceptorEvent dispatch = eventOnClass("slow-lettuce", "StatefulRedisConnectionImpl");
      assertNotNull(dispatch, "a real connection dispatch must publish slow-lettuce\n" + record());
      assertEquals("dispatch", dispatch.getMethodName());
      assertNotNull(
          eventOnClass("slow-lettuce", "RedisChannelHandler"),
          "the base-class hop it delegates to must report too, not instead\n" + record());
    }
  }

  @Test
  void aDispatchBelowTheThresholdPublishesNothing() throws Exception {
    try (PluginTestHarness harness =
        harness()
            .config("lettuce", "slowCommandThreshold", "100000")
            .install(new LettucePlugin())) {
      harness.weave(StatefulRedisConnectionImpl.class);

      ClientResources resources = ClientResources.create();
      RecordingRedisChannelWriter writer = new RecordingRedisChannelWriter(resources);
      try {
        StatefulRedisConnectionImpl<String, String> connection =
            new StatefulRedisConnectionImpl<String, String>(
                writer, NoPushHandler.INSTANCE, StringCodec.UTF8, Duration.ofSeconds(5));
        connection.dispatch(ping());
      } finally {
        resources.shutdown().awaitUninterruptibly(2000, TimeUnit.MILLISECONDS);
      }

      assertNull(
          event("lettuce", "slow-lettuce"),
          "a fast dispatch must not publish slow-lettuce\n" + record());
    }
  }

  /** The first event of the given type whose target class has the given simple name. */
  private InterceptorEvent eventOnClass(String type, String simpleName) {
    for (InterceptorEvent event : eventsOfPlugin("lettuce")) {
      if (type.equals(event.getType()) && simpleName.equals(event.getClassName())) {
        return event;
      }
    }
    return null;
  }

  private static RedisCommand<String, String, String> ping() {
    RedisCodec<String, String> codec = StringCodec.UTF8;
    return new Command<String, String, String>(
        CommandType.PING, new StatusOutput<String, String>(codec));
  }

  /** Accepts commands and hands them straight back; enough for dispatch, no server needed. */
  private static final class RecordingRedisChannelWriter implements RedisChannelWriter {

    private final AtomicInteger written = new AtomicInteger();
    private final ClientResources resources;

    private RecordingRedisChannelWriter(ClientResources resources) {
      this.resources = resources;
    }

    @Override
    public <K, V, T> RedisCommand<K, V, T> write(RedisCommand<K, V, T> command) {
      written.incrementAndGet();
      return command;
    }

    @Override
    public <K, V> Collection<RedisCommand<K, V, ?>> write(
        Collection<? extends RedisCommand<K, V, ?>> commands) {
      written.addAndGet(commands.size());
      return new java.util.ArrayList<RedisCommand<K, V, ?>>(commands);
    }

    @Override
    public void close() {
      // No transport to release.
    }

    @Override
    public CompletableFuture<Void> closeAsync() {
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public void reset() {
      // No transport state to reset.
    }

    @Override
    public void setConnectionFacade(ConnectionFacade facade) {
      // The connection facade is only used by a real transport.
    }

    @Override
    public void setAutoFlushCommands(boolean autoFlush) {
      // No buffered output.
    }

    @Override
    public void flushCommands() {
      // No buffered output.
    }

    @Override
    public ClientResources getClientResources() {
      return resources;
    }
  }

  /** A push handler with no listeners; the connection only forwards push messages to it. */
  private static final class NoPushHandler implements PushHandler {

    private static final NoPushHandler INSTANCE = new NoPushHandler();

    @Override
    public void addListener(io.lettuce.core.api.push.PushListener listener) {
      // No push listeners in this test.
    }

    @Override
    public void removeListener(io.lettuce.core.api.push.PushListener listener) {
      // No push listeners in this test.
    }

    @Override
    public Collection<io.lettuce.core.api.push.PushListener> getPushListeners() {
      return java.util.Collections.emptyList();
    }
  }
}
