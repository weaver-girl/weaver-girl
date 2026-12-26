package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.api.taint.Taint;
import com.github.cc11001100.weavergirl.api.taint.TaintFindings;
import com.github.cc11001100.weavergirl.plugins.jdbc.JdbcPlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.junit.jupiter.api.Test;

/**
 * The JDBC plugin, exercised against a real driver.
 *
 * <p>The plugin matches {@code byInterface(java.sql.Statement) + byNamePattern("execute|...")} and
 * {@code byInterface(java.sql.Connection) + byNamePattern("prepareStatement|...")}. The H2 classes
 * declare those interface methods themselves, so the interface spelling reaches them — the test
 * proves it by seeing the event the interceptor publishes for the {@code executeQuery} the statement
 * really ran.
 */
class JdbcPluginEndToEndTest extends HarnessSupport {

  @Test
  void aStatementExecutionPublishesTheSql() throws Exception {
    try (PluginTestHarness harness =
        harness().config("jdbc", "slowQueryThreshold", "0").install(new JdbcPlugin())) {
      assertTrue(harness.isActive("jdbc"), "the JDBC plugin has no instrumented library to require");
      try (Connection connection =
              DriverManager.getConnection(
                  "jdbc:h2:mem:jdbcharness" + System.nanoTime(), "sa", "");
          Statement statement = connection.createStatement()) {
        // The driver class is loaded on first connection; weaving it here is the retransform path a
        // running application takes when the agent attaches to an already-booted pool.
        harness.weave(statement.getClass());
        statement.executeQuery("select 42");
      }

      InterceptorEvent event = event("jdbc", "slow-query");
      assertNotNull(event, "an executed statement must publish slow-query\n" + record());
      assertEquals("executeQuery", event.getMethodName());
      assertEquals("select 42", event.getAttributes().get("sql"));
    }
  }

  @Test
  void aTaintedQueryReachesTheSqlSink() throws Exception {
    Taint.openScope();
    try (PluginTestHarness harness =
        harness().config("jdbc", "slowQueryThreshold", "0").install(new JdbcPlugin())) {
      Taint.tag("select 42", "http.parameter:q");
      try (Connection connection =
              DriverManager.getConnection(
                  "jdbc:h2:mem:jdbctaintharness" + System.nanoTime(), "sa", "");
          Statement statement = connection.createStatement()) {
        harness.weave(statement.getClass());
        statement.executeQuery("select 42");
      }

      InterceptorEvent finding = event("iast", TaintFindings.EVENT_TYPE);
      assertNotNull(finding, "a tainted SQL argument must reach SqlExecutionSink\n" + record());
      assertEquals(Taint.SINK_SQL, finding.getAttributes().get("sink"));
      assertEquals("http.parameter:q", finding.getAttributes().get("source"));
    } finally {
      Taint.closeScope();
    }
  }
}
