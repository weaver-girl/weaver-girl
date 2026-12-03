package com.github.cc11001100.weavergirl.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import com.github.cc11001100.weavergirl.core.status.AgentStatus;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The diagnostics capability switches on only when {@code diagnosticsPort} is set. */
class DiagnosticsPluginTest {

  @Test
  void disabledWithoutPort() {
    assertFalse(new DiagnosticsPlugin().isEnabled(context(Collections.emptyMap())));
  }

  @Test
  void enabledWhenPortSet() {
    assertTrue(new DiagnosticsPlugin().isEnabled(context(config("diagnosticsPort", "0"))));
  }

  @Test
  void invalidPortDoesNotThrow() {
    DiagnosticsPlugin plugin = new DiagnosticsPlugin();
    PluginContext context = context(config("diagnosticsPort", "not-a-port"));

    assertTrue(plugin.isEnabled(context));
    plugin.init(context);
    plugin.destroy();
  }

  @Test
  void endpointsAnswerOnceThePortIsSet() throws Exception {
    ServerSocket free = new ServerSocket(0);
    int port = free.getLocalPort();
    free.close();

    boolean before = InterceptorHolder.isInterceptionEnabled();
    DiagnosticsPlugin plugin = new DiagnosticsPlugin();
    try {
      plugin.init(context(config("diagnosticsPort", Integer.toString(port))));

      HttpURLConnection stats = get("http://localhost:" + port + "/stats");
      assertEquals(200, stats.getResponseCode());
      String statsBody = read(stats.getInputStream());
      assertTrue(statsBody.contains("\"interceptorInvocationCount\""), statsBody);
      assertTrue(statsBody.contains("\"topHooks\""), statsBody);
      assertTrue(statsBody.contains("\"circuitBreakers\""), statsBody);
      assertTrue(statsBody.contains("\"byteBuddyClassLoader\""), statsBody);

      HttpURLConnection metrics = get("http://localhost:" + port + "/metrics");
      assertEquals(200, metrics.getResponseCode());
      String metricsBody = read(metrics.getInputStream());
      assertTrue(metricsBody.contains("weavergirl_uptime_seconds"), metricsBody);
      assertTrue(metricsBody.contains("weavergirl_interceptor_invocations_total"), metricsBody);

      HttpURLConnection toggle = post("http://localhost:" + port + "/agent/interception", "{\"enabled\":false}");
      assertEquals(200, toggle.getResponseCode());
      assertTrue(read(toggle.getInputStream()).contains("\"enabled\":false"));
      assertFalse(InterceptorHolder.isInterceptionEnabled());

      HttpURLConnection rejected = get("http://localhost:" + port + "/agent/interception");
      assertEquals(405, rejected.getResponseCode());

      // Re-enabling must also clear emergency mode: before this branch existed, an operator whose
      // backend recovered still needed a restart. The response reports both fields.
      com.github.cc11001100.weavergirl.core.graceful.GracefulDegradationManager.enterEmergencyMode(
          "test");
      HttpURLConnection enable =
          post("http://localhost:" + port + "/agent/interception", "{\"enabled\":true}");
      assertEquals(200, enable.getResponseCode());
      String enabledBody = read(enable.getInputStream());
      assertTrue(enabledBody.contains("\"enabled\":true"), enabledBody);
      assertTrue(enabledBody.contains("\"emergencyMode\":false"), enabledBody);
      assertTrue(InterceptorHolder.isInterceptionEnabled());
      assertFalse(
          com.github.cc11001100.weavergirl.core.graceful.GracefulDegradationManager
              .isEmergencyMode());
    } finally {
      plugin.destroy();
      InterceptorHolder.setInterceptionEnabled(before, "test");
    }
  }

  @Test
  void endpointAuthTokenProtectsTheKillSwitch() throws Exception {
    ServerSocket free = new ServerSocket(0);
    int port = free.getLocalPort();
    free.close();

    Map<String, String> cfg = config("diagnosticsPort", Integer.toString(port));
    cfg.put("endpointAuthToken", "s3cret");

    boolean before = InterceptorHolder.isInterceptionEnabled();
    DiagnosticsPlugin plugin = new DiagnosticsPlugin();
    try {
      plugin.init(context(cfg));

      // No header -> 401 on every endpoint, including the kill-switch.
      assertEquals(401, get("http://localhost:" + port + "/stats").getResponseCode());
      assertEquals(401, get("http://localhost:" + port + "/metrics").getResponseCode());
      assertEquals(
          401,
          post("http://localhost:" + port + "/agent/interception", "{\"enabled\":false}", null)
              .getResponseCode());
      assertTrue(InterceptorHolder.isInterceptionEnabled(), "an unauthenticated POST must not flip it");

      // With the bearer token -> normal behaviour.
      assertEquals(
          200, get("http://localhost:" + port + "/stats", "Bearer s3cret").getResponseCode());
      HttpURLConnection toggle =
          post("http://localhost:" + port + "/agent/interception", "{\"enabled\":false}", "Bearer s3cret");
      assertEquals(200, toggle.getResponseCode());
      assertFalse(InterceptorHolder.isInterceptionEnabled());
    } finally {
      plugin.destroy();
      InterceptorHolder.setInterceptionEnabled(before, "test");
    }
  }

  @Test
  void statsRendersHooksBreakersAndEscapes() throws Exception {
    // Populate the global counters the endpoint reads: one fast call, one slow failure, and a
    // hook that trips its breaker. Names carry a quote and a backslash to exercise the JSON and
    // Prometheus escaping paths.
    String hook = "weird\"\\hook";
    AgentStatus status = AgentStatus.getInstance();
    // A large total keeps this hook inside the endpoint's top-10 window even when other tests in
    // the same JVM have already recorded samples.
    status.recordInterceptorInvocation(hook, true, 2_000_000L);
    status.recordInterceptorInvocation(hook, false, 5_000_000_000L);
    for (int i = 0; i < 5; i++) {
      InterceptorHolder.recordInterceptorFailure(hook);
    }

    ServerSocket free = new ServerSocket(0);
    int port = free.getLocalPort();
    free.close();

    DiagnosticsPlugin plugin = new DiagnosticsPlugin();
    try {
      plugin.init(context(config("diagnosticsPort", Integer.toString(port))));

      String statsBody = read(get("http://localhost:" + port + "/stats").getInputStream());
      assertTrue(statsBody.contains("\"topHooks\":[{"), statsBody);
      assertTrue(statsBody.contains("\"invocations\":2"), statsBody);
      assertTrue(statsBody.contains("\"errors\":1"), statsBody);
      assertTrue(statsBody.contains("\"slowCalls\":1"), statsBody);
      assertTrue(statsBody.contains("\"avgMicros\":2501000.000"), statsBody);
      assertTrue(statsBody.contains("weird\\\"\\\\hook"), statsBody);
      assertTrue(statsBody.contains("\"circuitBreakers\":[{"), statsBody);
      assertTrue(statsBody.contains("\"open\":true"), statsBody);
      assertTrue(statsBody.contains("\"timesTripped\":1"), statsBody);

      String metricsBody = read(get("http://localhost:" + port + "/metrics").getInputStream());
      assertTrue(
          metricsBody.contains("weavergirl_interceptor_duration_seconds_count"), metricsBody);
      assertTrue(metricsBody.contains("hook=\"weird\\\"\\\\hook\""), metricsBody);
      assertTrue(metricsBody.contains("weavergirl_interceptor_duration_seconds_bucket"), metricsBody);
    } finally {
      plugin.destroy();
      InterceptorHolder.setRegistry(null);
    }
  }

  @Test
  void uninstallRunsTheHookAndReleasesTheLiveSlot() throws Exception {
    ServerSocket free = new ServerSocket(0);
    int port = free.getLocalPort();
    free.close();

    // Stand in for the agent's detach path: the hook must actually be invoked (unweave + teardown)
    // and the one-instance slot released, or a later attach would be refused.
    assertTrue(
        InterceptorHolder.claimAgentInstance(), "test starts with no agent instance claimed");
    CountingHook hook = new CountingHook();
    InterceptorHolder.setUnweaveHook(hook);
    DiagnosticsPlugin plugin = new DiagnosticsPlugin();
    try {
      plugin.init(context(config("diagnosticsPort", Integer.toString(port))));

      HttpURLConnection post =
          post("http://localhost:" + port + "/agent/uninstall", "{}");
      assertEquals(202, post.getResponseCode());
      assertTrue(read(post.getInputStream()).contains("\"uninstalled\":true"));

      // The work is on a background thread; wait for it, then assert both effects.
      hook.await();
      assertTrue(
          InterceptorHolder.claimAgentInstance(),
          "releaseAgentInstance must have freed the slot for a later attach");
      InterceptorHolder.releaseAgentInstance();

      assertEquals(405, get("http://localhost:" + port + "/agent/uninstall").getResponseCode());
    } finally {
      plugin.destroy();
      InterceptorHolder.setUnweaveHook(null);
      InterceptorHolder.releaseAgentInstance();
    }
  }

  @Test
  void uninstallWithoutAHookAnswers503() throws Exception {
    ServerSocket free = new ServerSocket(0);
    int port = free.getLocalPort();
    free.close();

    InterceptorHolder.setUnweaveHook(null);
    DiagnosticsPlugin plugin = new DiagnosticsPlugin();
    try {
      plugin.init(context(config("diagnosticsPort", Integer.toString(port))));

      HttpURLConnection post =
          post("http://localhost:" + port + "/agent/uninstall", "{}");
      assertEquals(503, post.getResponseCode());
      assertTrue(read(post.getErrorStream()).contains("no unweave hook installed"));
    } finally {
      plugin.destroy();
    }
  }

  private static HttpURLConnection get(String url) throws Exception {
    return get(url, null);
  }

  private static HttpURLConnection get(String url, String authorization) throws Exception {
    HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
    conn.setConnectTimeout(2000);
    conn.setReadTimeout(2000);
    if (authorization != null) {
      conn.setRequestProperty("Authorization", authorization);
    }
    return conn;
  }

  private static HttpURLConnection post(String url, String body) throws Exception {
    return post(url, body, null);
  }

  private static HttpURLConnection post(String url, String body, String authorization)
      throws Exception {
    HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
    conn.setConnectTimeout(2000);
    conn.setReadTimeout(2000);
    conn.setRequestMethod("POST");
    if (authorization != null) {
      conn.setRequestProperty("Authorization", authorization);
    }
    conn.setDoOutput(true);
    OutputStream out = conn.getOutputStream();
    out.write(body.getBytes(StandardCharsets.UTF_8));
    out.close();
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
        registry(), config, DiagnosticsPlugin.NAME);
  }

  private static InterceptorRegistry registry() {
    return new com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry();
  }

  /** The hook the agent would install; records that it ran and releases the live slot like detach. */
  private static final class CountingHook implements Runnable {
    private final java.util.concurrent.CountDownLatch ran =
        new java.util.concurrent.CountDownLatch(1);

    @Override
    public void run() {
      InterceptorHolder.releaseAgentInstance();
      ran.countDown();
    }

    void await() throws InterruptedException {
      assertTrue(ran.await(5, java.util.concurrent.TimeUnit.SECONDS), "uninstall hook must run");
    }
  }
}
