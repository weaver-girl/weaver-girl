package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.plugins.druid.DruidPlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import java.sql.Connection;
import org.junit.jupiter.api.Test;

/**
 * The Druid plugin, exercised against a real Druid pool.
 *
 * <p>{@code DruidDataSource} and {@code DruidPooledConnection} are named exactly by the plugin, and
 * the statement wrapper is matched by {@code bySuperClass(StatementProxyImpl)}. The pool below is a
 * real one driving H2, so the events prove the advice ran inside Druid's own classes.
 */
class DruidPluginEndToEndTest extends HarnessSupport {

  @Test
  void connectionAcquisitionPublishesSlowDruidConnection() throws Exception {
    Class<?> dataSourceClass = Class.forName("com.alibaba.druid.pool.DruidDataSource");
    Class<?> pooledConnection = Class.forName("com.alibaba.druid.pool.DruidPooledConnection");

    try (PluginTestHarness harness =
        harness().config("druid", "slowConnectionThreshold", "0").install(new DruidPlugin())) {
      assertTrue(harness.isActive("druid"), "Druid is on the test class path");
      harness.weave(dataSourceClass, pooledConnection);

      com.alibaba.druid.pool.DruidDataSource dataSource =
          new com.alibaba.druid.pool.DruidDataSource();
      dataSource.setUrl("jdbc:h2:mem:druidharness" + System.nanoTime());
      dataSource.setUsername("sa");
      dataSource.setPassword("");
      dataSource.setDriverClassName("org.h2.Driver");
      dataSource.setMaxActive(2);
      try (Connection connection = dataSource.getConnection()) {
        assertNotNull(connection);
      } finally {
        dataSource.close();
      }

      InterceptorEvent event = event("druid", "slow-druid-connection");
      assertNotNull(
          event,
          "a Druid pool acquisition must publish slow-druid-connection\n" + record());
      assertEquals("getConnection", event.getMethodName());
      assertEquals("DruidDataSource", event.getClassName());
    }
  }

  @Test
  void aStatementExecutionPublishesSlowDruidSql() throws Exception {
    Class<?> dataSourceClass = Class.forName("com.alibaba.druid.pool.DruidDataSource");
    Class<?> pooledConnection = Class.forName("com.alibaba.druid.pool.DruidPooledConnection");
    // The prepared-statement wrapper the pool hands out declares its own executeQuery; the
    // generic StatementProxyImpl only covers Statement.execute(sql), which a prepared statement
    // never calls. That is why the SQL test names the class the application actually uses.
    Class<?> pooledPreparedStatement =
        Class.forName("com.alibaba.druid.pool.DruidPooledPreparedStatement");

    try (PluginTestHarness harness =
        harness().config("druid", "slowSqlThreshold", "0").install(new DruidPlugin())) {
      harness.weave(dataSourceClass, pooledConnection, pooledPreparedStatement);

      com.alibaba.druid.pool.DruidDataSource dataSource =
          new com.alibaba.druid.pool.DruidDataSource();
      dataSource.setUrl("jdbc:h2:mem:druidharnesssql" + System.nanoTime());
      dataSource.setUsername("sa");
      dataSource.setPassword("");
      dataSource.setDriverClassName("org.h2.Driver");
      dataSource.setMaxActive(2);
      try (Connection connection = dataSource.getConnection();
          java.sql.PreparedStatement statement = connection.prepareStatement("select 1")) {
        statement.executeQuery();
      } finally {
        dataSource.close();
      }

      InterceptorEvent event = eventOfMethod("druid", "slow-druid-sql", "executeQuery");
      assertNotNull(
          event, "a Druid statement execution must publish slow-druid-sql\n" + record());
    }
  }
}
