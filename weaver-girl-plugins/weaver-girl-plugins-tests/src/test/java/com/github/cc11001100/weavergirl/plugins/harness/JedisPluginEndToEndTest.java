package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.plugins.jedis.JedisPlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.Connection;
import redis.clients.jedis.Protocol;
import weaverfixture.HarnessJedisSocketFactory;

/**
 * The Jedis plugin, exercised against a real {@code redis.clients.jedis.Connection}.
 *
 * <p>The defect this locks down is the declaring-class blind spot: {@code sendCommand} is declared
 * on {@code Connection} itself, and {@code bySuperClass(Connection)} excludes the class it names
 * while a subclass is only woven for methods it declares. The plugin therefore registers the
 * exact-name definition as well, and this test drives a real command through that class (the
 * socket is a loopback sink, not a server) so a return to the single-spelling definition turns
 * the test red.
 *
 * <p>The error half matters even more than the slow half: a socket that refuses the connection
 * makes {@code sendCommand} throw {@code JedisConnectionException} from the transport, and the
 * plugin must report that as {@code jedis-error} rather than swallow it with the exception
 * escaping the advice.
 */
class JedisPluginEndToEndTest extends HarnessSupport {

  @Test
  void aRealCommandPublishesSlowJedis() throws Exception {
    Class<?> connectionClass = Connection.class;

    try (HarnessJedisSocketFactory sink = HarnessJedisSocketFactory.start();
        PluginTestHarness harness =
            harness().config("jedis", "slowCommandThreshold", "0").install(new JedisPlugin())) {
      harness.weave(connectionClass);

      Connection connection =
          new Connection(sink);
      connection.sendCommand(Protocol.Command.PING);
      connection.close();

      InterceptorEvent sent = eventOfMethod("jedis", "slow-jedis", "sendCommand");
      assertNotNull(sent, "a real PING over the sink must publish slow-jedis\n" + record());
      assertEquals("Connection", sent.getClassName());
    }
  }

  @Test
  void aFastCommandIsNotReportedSlow() throws Exception {
    Class<?> connectionClass = Connection.class;

    try (HarnessJedisSocketFactory sink = HarnessJedisSocketFactory.start();
        PluginTestHarness harness =
            harness()
                .config("jedis", "slowCommandThreshold", "100000")
                .install(new JedisPlugin())) {
      harness.weave(connectionClass);

      Connection connection =
          new Connection(sink);
      connection.sendCommand(Protocol.Command.PING);
      connection.close();

      assertNull(
          event("jedis", "slow-jedis"),
          "a fast command must not publish slow-jedis\n" + record());
    }
  }

  @Test
  void aRefusedSocketIsReportedAsAnError() throws Exception {
    Class<?> connectionClass = Connection.class;

    try (HarnessJedisSocketFactory sink = HarnessJedisSocketFactory.start();
        PluginTestHarness harness = harness().install(new JedisPlugin())) {
      harness.weave(connectionClass);

      // Close the sink before the command so the connect fails inside sendCommand's byte[]...
      // overload, which is the path every String overload delegates to. The port the factory
      // still reports is the one it listened on, so the refused connect is a real one.
      sink.close();
      Connection connection =
          new Connection(sink);
      try {
        connection.sendCommand(Protocol.Command.PING);
      } catch (redis.clients.jedis.exceptions.JedisConnectionException expected) {
        // The transport exception is what the advice's onException observes; it is the event
        // under test, not the failure.
      } finally {
        connection.close();
      }

      assertNotNull(
          event("jedis", "jedis-error"),
          "a refused socket must publish jedis-error\n" + record());
    }
  }
}
