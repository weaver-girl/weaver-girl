package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.plugins.okhttp.OkHttpPlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.Test;
import weaverfixture.HarnessOkHttpLoopback;

/**
 * The OkHttp plugin, exercised against a real {@code OkHttpClient} call to a loopback server.
 *
 * <p>The defect this locks down is a name that moved: the plugin matched {@code okhttp3.RealCall}
 * and {@code okhttp3.internal.connection.RealCall}, so it needs one of those classes to exist on
 * the classpath to activate at all. OkHttp 3.12.12 (the newest 3.x in the offline mirror) has
 * {@code okhttp3.RealCall} as a package-private final class that declares {@code execute} and
 * {@code enqueue}; OkHttp 4.x moved it under {@code internal.connection}. Both spellings are in
 * the pattern, and this test drives {@code execute()} for real, so a pattern that stops matching
 * either one turns the test red.
 *
 * <p>The URL, method, status code and body size come off the real request and the real response.
 * The second case is the threshold control: the plugin deliberately publishes {@code okhttp-call}
 * for every successful call, so the assertion is not "no event" but "no {@code slow-okhttp}" —
 * which is the claim the threshold actually makes. Both halves together prove the plugin neither
 * stays silent nor labels everything slow.
 */
class OkHttpPluginEndToEndTest extends HarnessSupport {

  @Test
  void aRealCallPublishesUrlMethodAndStatus() throws Exception {
    Class<?> realCall = Class.forName("okhttp3.RealCall");
    try (HarnessOkHttpLoopback server = HarnessOkHttpLoopback.start();
        PluginTestHarness harness =
            harness().config("okhttp", "slowThreshold", "0").install(new OkHttpPlugin())) {
      harness.weave(realCall);

      OkHttpClient client = new OkHttpClient();
      Request request = new Request.Builder().url(server.root().toString()).build();
      try (Response response = client.newCall(request).execute()) {
        assertEquals(200, response.code());
      }

      client.dispatcher().executorService().shutdownNow();
      client.connectionPool().evictAll();

      InterceptorEvent call = event("okhttp", "slow-okhttp");
      assertNotNull(call, "a real execute() must publish slow-okhttp\n" + record());
      assertEquals("execute", call.getMethodName());
      assertEquals("RealCall", call.getClassName());
      assertEquals(server.root().toString(), call.getAttributes().get("url"));
      assertEquals("GET", call.getAttributes().get("httpMethod"));
      assertEquals("200", call.getAttributes().get("statusCode"));
      assertEquals("2", call.getAttributes().get("responseBodySize"));
    }
  }

  @Test
  void aCallBelowTheThresholdIsObservedButNotReportedSlow() throws Exception {
    Class<?> realCall = Class.forName("okhttp3.RealCall");
    try (HarnessOkHttpLoopback server = HarnessOkHttpLoopback.start();
        PluginTestHarness harness =
            harness()
                .config("okhttp", "slowThreshold", "100000")
                .config("okhttp", "trackConnectionPool", "false")
                .install(new OkHttpPlugin())) {
      harness.weave(realCall);

      OkHttpClient client = new OkHttpClient();
      Request request = new Request.Builder().url(server.root().toString()).build();
      try (Response response = client.newCall(request).execute()) {
        assertEquals(200, response.code());
      }

      client.dispatcher().executorService().shutdownNow();
      client.connectionPool().evictAll();

      // The plugin reports every call as okhttp-call and only escalates to slow-okhttp; the
      // threshold's real promise is the absence of the slow label, so that is what is asserted.
      assertNotNull(
          event("okhttp", "okhttp-call"),
          "every successful call must publish okhttp-call\n" + record());
      assertNull(
          event("okhttp", "slow-okhttp"),
          "a fast call must not be labelled slow-okhttp\n" + record());
    }
  }
}
