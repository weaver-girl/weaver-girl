package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.plugins.hikari.HikariPlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import java.sql.Connection;
import org.junit.jupiter.api.Test;

/**
 * The HikariCP plugin, exercised against a real HikariCP pool.
 *
 * <p>The defect this locks down: the plugin spelled both pointcuts {@code bySuperClass}, and that
 * matcher excludes the class it names while a subclass is woven only for methods it declares itself.
 * {@code HikariPool} is final and declares {@code getConnection} itself; {@code ProxyConnection}
 * declares {@code close} and {@code HikariProxyConnection} merely inherits it. The old spelling
 * therefore wove neither, and a real heap using HikariCP produced no pool events at all. The
 * definitions that fire here are matched by the declaring class's exact name.
 */
class HikariPluginEndToEndTest extends HarnessSupport {

  @Test
  void poolAcquireAndConnectionCloseFireOnARealPool() throws Exception {
    Class<?> pool = Class.forName("com.zaxxer.hikari.pool.HikariPool");
    Class<?> proxyConnection = Class.forName("com.zaxxer.hikari.pool.ProxyConnection");

    try (PluginTestHarness harness = harness().install(new HikariPlugin())) {
      assertTrue(harness.isActive("hikari"), "HikariCP is on the test class path");
      harness.weave(pool, proxyConnection);

      com.zaxxer.hikari.HikariConfig config = new com.zaxxer.hikari.HikariConfig();
      config.setJdbcUrl("jdbc:h2:mem:hikariharness" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
      config.setUsername("sa");
      config.setPassword("");
      config.setMaximumPoolSize(2);
      try (com.zaxxer.hikari.HikariDataSource dataSource =
          new com.zaxxer.hikari.HikariDataSource(config)) {
        Connection connection = dataSource.getConnection();
        assertNotNull(connection);
        connection.close();
      }

      InterceptorEvent acquire = eventOfMethod("hikari", "pool-acquire", "getConnection");
      assertNotNull(acquire, "the pool must publish pool-acquire once the class is woven\n" + record());
      assertEquals(
          "com.zaxxer.hikari.pool.HikariPool",
          acquire.getClassName(),
          "the pool events name the class fully: " + record());

      InterceptorEvent close = eventOfMethod("hikari", "connection-close", "close");
      assertNotNull(close, "the pool must publish connection-close\n" + record());
      assertEquals("com.zaxxer.hikari.pool.ProxyConnection", close.getClassName());
    }
  }

  @Test
  void acquireFailureIsReportedAsAnErrorEvent() throws Exception {
    Class<?> pool = Class.forName("com.zaxxer.hikari.pool.HikariPool");

    try (PluginTestHarness harness = harness().install(new HikariPlugin())) {
      harness.weave(pool);

      com.zaxxer.hikari.HikariConfig config = new com.zaxxer.hikari.HikariConfig();
      config.setJdbcUrl("jdbc:h2:mem:hikariharnesserror" + System.nanoTime());
      config.setUsername("sa");
      config.setPassword("");
      config.setMaximumPoolSize(1);
      // HikariCP rejects anything under 250ms, so this is the shortest legal wait.
      config.setConnectionTimeout(250);
      try (com.zaxxer.hikari.HikariDataSource dataSource =
          new com.zaxxer.hikari.HikariDataSource(config)) {
        // Hold the only connection, then ask for a second one so the acquisition times out.
        Connection held = dataSource.getConnection();
        try {
          dataSource.getConnection();
        } catch (java.sql.SQLException expected) {
          // The event, not the exception, is what this test is about.
        } finally {
          held.close();
        }
      }

      assertNotNull(
          event("hikari", "pool-acquire-error"),
          "a failed acquisition must publish pool-acquire-error\n" + record());
    }
  }
}
