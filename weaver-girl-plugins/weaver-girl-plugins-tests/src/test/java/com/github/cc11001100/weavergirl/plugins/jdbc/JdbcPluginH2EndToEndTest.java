package com.github.cc11001100.weavergirl.plugins.jdbc;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventListener;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher;
import com.github.cc11001100.weavergirl.api.taint.Taint;
import com.github.cc11001100.weavergirl.api.taint.TaintFindings;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.core.sampling.SamplingController;
import com.github.cc11001100.weavergirl.core.switches.GlobalInterceptionSwitch;
import com.github.cc11001100.weavergirl.core.transformer.WeaverTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * R3 end-to-end: the JDBC plugin's interface pointcuts must weave a real driver and emit a SQL
 * finding for a tainted query.
 *
 * <p>The reported failure was that {@code byInterface(java.sql.Statement) + byNamePattern(...)}
 * never matched on H2 — two engines, no finding — while an exact class name did. That traced back to
 * two separate defects: the name-pattern fast filter rejected valid names, and the definition path
 * had no plan for a pattern at all. Both are fixed, and this test drives the real plugin against the
 * real driver with the real transformer, so a regression in either one shows as a missing finding.
 *
 * <p>H2 is loaded <em>after</em> the transformer installs on purpose: in a running application the
 * driver loads when the first connection is made, which is the definition path. That is exactly the
 * one that used to miss.
 */
class JdbcPluginH2EndToEndTest {

  private static Instrumentation instrumentation;

  @BeforeAll
  static void attach() {
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable failure) {
      System.out.println("H2-E2E-ATTACH-FAILED " + failure);
      instrumentation = null;
    }
    Assumptions.assumeTrue(instrumentation != null, "Byte Buddy attach unavailable");
  }

  private DefaultInterceptorRegistry registry;
  private WeaverTransformer transformer;
  private final List<InterceptorEvent> findings = new ArrayList<>();
  private InterceptorEventListener listener;

  @BeforeEach
  void setUp() {
    registry = new DefaultInterceptorRegistry();
    InterceptorHolder.setRegistry(registry);
    resetGlobalInterceptionSwitch();
    SamplingController.getInstance().setSamplingRate(1);
    SamplingController.getInstance().resetCounter();
    InterceptorEventPublisher.getInstance().clearHistory();
  }

  @AfterEach
  void tearDown() {
    if (listener != null) {
      InterceptorEventPublisher.getInstance().removeListener(listener);
      listener = null;
    }
    if (transformer != null) {
      transformer.unweave();
      transformer = null;
    }
    InterceptorHolder.setRegistry(null);
    resetGlobalInterceptionSwitch();
    SamplingController.getInstance().setSamplingRate(1);
    SamplingController.getInstance().resetCounter();
    Taint.closeScope();
  }

  private static void resetGlobalInterceptionSwitch() {
    try {
      Field enabledField = GlobalInterceptionSwitch.class.getDeclaredField("enabled");
      enabledField.setAccessible(true);
      enabledField.setBoolean(null, true);
      Field toggleCountField = GlobalInterceptionSwitch.class.getDeclaredField("toggleCount");
      toggleCountField.setAccessible(true);
      ((java.util.concurrent.atomic.AtomicLong) toggleCountField.get(null)).set(0);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private void collectFindings() {
    findings.clear();
    listener =
        new InterceptorEventListener() {
          @Override
          public void onEvent(InterceptorEvent event) {
            if (TaintFindings.EVENT_TYPE.equals(event.getType())) {
              findings.add(event);
            }
          }
        };
    InterceptorEventPublisher.getInstance().addListener(listener);
  }

  private void installPluginAndTransformer() {
    JdbcPlugin plugin = new JdbcPlugin();
    plugin.init(
        new com.github.cc11001100.weavergirl.api.plugin.PluginContext() {
          @Override
          public com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry getRegistry() {
            return registry;
          }

          @Override
          public String getConfig(String key) {
            return null;
          }

          @Override
          public String getConfig(String key, String defaultValue) {
            return defaultValue;
          }

          @Override
          public java.util.Map<String, String> getAllConfig() {
            return java.util.Collections.emptyMap();
          }

          @Override
          public String getPluginName() {
            return "jdbc";
          }
        });
    plugin.registerInterceptors(registry);
    transformer = new WeaverTransformer(registry);
    // eager = true: the install-time retransform pass visits classes loaded before install. H2 is
    // loaded after, so this also proves the definition path is what has to weave the fresh driver.
    transformer.install(instrumentation, true);
  }

  @Test
  void aStatementExecuteOfATaintedQueryIsAFindingOnH2() throws Exception {
    collectFindings();
    installPluginAndTransformer();

    // The driver loads now, after install — the definition path.
    Class.forName("org.h2.Driver");
    Connection connection = DriverManager.getConnection("jdbc:h2:mem:" + uniqueDb(), "sa", "");
    connection.createStatement().execute("CREATE TABLE users (id INT, name VARCHAR(64))");

    Taint.openScope();
    // The SQL handed to the driver is tagged directly: this test is about whether the interface +
    // name-pattern pointcut weaves the driver's execute method, not about string-concat
    // propagation (that is the taint plugin's String/StringBuilder advice, installed separately).
    String sql = "SELECT id FROM users WHERE name = 'admin'";
    Taint.tag(sql, "http.parameter:q");

    Statement statement = connection.createStatement();
    statement.executeQuery(sql);

    assertNotNull(
        statement,
        "the statement must run: a VerifyError in a woven method would fail here");
    assertTrue(
        findings.stream()
            .anyMatch(
                f ->
                    "sql".equals(f.getAttributes().get("sink"))
                        && "http.parameter:q".equals(f.getAttributes().get("source"))),
        "a byInterface(Statement) + byNamePattern execute pointcut must fire on a real driver: "
            + findings);
  }

  @Test
  void prepareStatementOfATaintedQueryIsAFindingOnH2() throws Exception {
    collectFindings();
    installPluginAndTransformer();

    Class.forName("org.h2.Driver");
    Connection connection = DriverManager.getConnection("jdbc:h2:mem:" + uniqueDb(), "sa", "");
    connection.createStatement().execute("CREATE TABLE users (id INT, name VARCHAR(64))");

    Taint.openScope();
    String sql = "SELECT id FROM users WHERE name = 'admin'";
    Taint.tag(sql, "http.parameter:q");
    connection.prepareStatement(sql);

    assertTrue(
        findings.stream()
            .anyMatch(
                f ->
                    "sql".equals(f.getAttributes().get("sink"))
                        && "http.parameter:q".equals(f.getAttributes().get("source"))),
        "a byInterface(Connection) + byNamePattern prepareStatement pointcut must fire: "
            + findings);
  }

  private static String uniqueDb() {
    return "db" + System.nanoTime();
  }
}
