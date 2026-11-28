package com.github.cc11001100.weavergirl.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The health capability switches on only when {@code healthPort} is set, and then answers probes. */
class HealthPluginTest {

  @Test
  void disabledWithoutPort() {
    assertFalse(new HealthPlugin().isEnabled(context(Collections.emptyMap())));
  }

  @Test
  void enabledWhenPortSet() {
    assertTrue(new HealthPlugin().isEnabled(context(config("healthPort", "0"))));
  }

  /**
   * The documented {@code endpointMaxThreads} key must reach the server's executor. Before the
   * wiring fix the plugins passed a literal 0 and this key silently did nothing; assert here that
   * the configured ceiling is the one used.
   */
  @Test
  void endpointMaxThreadsKeySetsTheExecutorCeiling() throws Exception {
    ServerSocket free = new ServerSocket(0);
    int port = free.getLocalPort();
    free.close();

    HealthPlugin plugin = new HealthPlugin();
    try {
      Map<String, String> cfg = new HashMap<>();
      cfg.put("healthPort", Integer.toString(port));
      cfg.put("endpointMaxThreads", "3");
      plugin.init(context(cfg));
      java.lang.reflect.Field field = HealthPlugin.class.getDeclaredField("server");
      field.setAccessible(true);
      com.sun.net.httpserver.HttpServer server =
          (com.sun.net.httpserver.HttpServer) field.get(plugin);
      java.util.concurrent.Executor executor = server.getExecutor();
      assertTrue(executor instanceof java.util.concurrent.ThreadPoolExecutor, "expected a bounded pool");
      assertEquals(3, ((java.util.concurrent.ThreadPoolExecutor) executor).getMaximumPoolSize());
    } finally {
      plugin.destroy();
    }
  }

  @Test
  void invalidPortDoesNotThrow() {
    HealthPlugin plugin = new HealthPlugin();
    PluginContext context = context(config("healthPort", "not-a-port"));

    assertTrue(plugin.isEnabled(context));
    plugin.init(context);
    plugin.destroy();
  }

  @Test
  void probesAnswerOnceThePortIsSet() throws Exception {
    ServerSocket free = new ServerSocket(0);
    int port = free.getLocalPort();
    free.close();

    InterceptorRegistry registry = registry();
    registry.register(
        new InterceptorDefinition(
            "test-health",
            new Pointcut(ClassMatcher.byName("Test"), MethodMatcher.any()),
            new Interceptor() {}));
    InterceptorHolder.setRegistry(registry);

    HealthPlugin plugin = new HealthPlugin();
    try {
      plugin.init(context(config("healthPort", Integer.toString(port))));

      HttpURLConnection health = get("http://localhost:" + port + "/health");
      assertEquals(200, health.getResponseCode());
      String body = read(health.getInputStream());
      assertTrue(body.contains("\"status\":\"UP\""), body);
      assertTrue(body.contains("\"agent\":\"weaver-girl\""), body);
      assertTrue(body.contains("\"uptimeSeconds\""), body);

      HttpURLConnection ready = get("http://localhost:" + port + "/ready");
      assertEquals(200, ready.getResponseCode());
      String readyBody = read(ready.getInputStream());
      assertTrue(readyBody.contains("\"status\":\"READY\""), readyBody);
      assertTrue(readyBody.contains("\"interceptorCount\":1"), readyBody);
    } finally {
      plugin.destroy();
      InterceptorHolder.setRegistry(null);
    }
  }

  @Test
  void healthChecksAreIncludedInProbesAndFailTheChecksEndpointWhenDown() throws Exception {
    ServerSocket free = new ServerSocket(0);
    int port = free.getLocalPort();
    free.close();

    com.github.cc11001100.weavergirl.api.observability.HealthChecks.register(
        check("orders-db", com.github.cc11001100.weavergirl.api.observability.HealthCheckResult::up));
    com.github.cc11001100.weavergirl.api.observability.HealthChecks.register(
        check(
            "payments",
            () ->
                com.github.cc11001100.weavergirl.api.observability.HealthCheckResult.down(
                    "gateway unreachable")));

    InterceptorHolder.setRegistry(registry());
    HealthPlugin plugin = new HealthPlugin();
    try {
      plugin.init(context(config("healthPort", Integer.toString(port))));

      HttpURLConnection health = get("http://localhost:" + port + "/health");
      assertEquals(200, health.getResponseCode(), "liveness must not depend on a plugin check");
      String body = read(health.getInputStream());
      assertTrue(body.contains("\"checks\":{"), body);
      assertTrue(body.contains("\"orders-db\":{\"status\":\"UP\""), body);
      assertTrue(body.contains("gateway unreachable"), body);

      HttpURLConnection checks = get("http://localhost:" + port + "/health/checks");
      assertEquals(503, checks.getResponseCode());
      String checksBody = read(checks.getErrorStream());
      assertTrue(checksBody.contains("\"status\":\"DOWN\""), checksBody);
    } finally {
      plugin.destroy();
      InterceptorHolder.setRegistry(null);
      com.github.cc11001100.weavergirl.api.observability.HealthChecks.clear();
    }
  }

  private static com.github.cc11001100.weavergirl.api.observability.HealthCheck check(
      String name,
      java.util.function.Supplier<
              com.github.cc11001100.weavergirl.api.observability.HealthCheckResult>
          body) {
    return new com.github.cc11001100.weavergirl.api.observability.HealthCheck() {
      @Override
      public String name() {
        return name;
      }

      @Override
      public com.github.cc11001100.weavergirl.api.observability.HealthCheckResult check() {
        return body.get();
      }
    };
  }

  @Test
  void notReadyBeforeAnythingIsRegistered() throws Exception {
    ServerSocket free = new ServerSocket(0);
    int port = free.getLocalPort();
    free.close();

    InterceptorHolder.setRegistry(registry());
    HealthPlugin plugin = new HealthPlugin();
    try {
      plugin.init(context(config("healthPort", Integer.toString(port))));

      HttpURLConnection ready = get("http://localhost:" + port + "/ready");
      assertEquals(503, ready.getResponseCode());
      String body = read(ready.getErrorStream());
      assertTrue(body.contains("\"status\":\"NOT_READY\""), body);
    } finally {
      plugin.destroy();
      InterceptorHolder.setRegistry(null);
    }
  }

  private static HttpURLConnection get(String url) throws Exception {
    HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
    conn.setConnectTimeout(2000);
    conn.setReadTimeout(2000);
    return conn;
  }

  private static String read(InputStream in) throws Exception {
    BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
    StringBuilder body = new StringBuilder();
    String line;
    while ((line = reader.readLine()) != null) {
      body.append(line);
    }
    reader.close();
    return body.toString();
  }

  private static Map<String, String> config(String key, String value) {
    Map<String, String> config = new HashMap<>();
    config.put(key, value);
    return config;
  }

  private static PluginContext context(Map<String, String> config) {
    return new com.github.cc11001100.weavergirl.core.plugin.DefaultPluginContext(
        registry(), config, HealthPlugin.NAME);
  }

  private static InterceptorRegistry registry() {
    return new com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry();
  }
}
