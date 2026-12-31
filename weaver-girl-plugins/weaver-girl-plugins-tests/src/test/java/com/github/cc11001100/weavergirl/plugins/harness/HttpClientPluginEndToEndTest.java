package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.plugins.httpclient.HttpClientPlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.protocol.HttpContext;
import org.junit.jupiter.api.Test;
import weaverfixture.HarnessFailingHttpClient;
import weaverfixture.HarnessHttpClient;

/**
 * The Apache HttpClient plugin, exercised against a real {@code CloseableHttpClient}.
 *
 * <p>The plugin's join point is {@code bySuperClass(CloseableHttpClient) + methodPattern("execute|
 * doExecute")}. The library's own clients only declare {@code doExecute} — the {@code execute}
 * overloads live on the abstract base — so a test that wants to see the {@code execute} half fire
 * names a subclass that overrides it, as {@link HarnessHttpClient} does. The URL, method and status
 * code the plugin reports are read off the real request and the real response.
 */
class HttpClientPluginEndToEndTest extends HarnessSupport {

  @Test
  void aHttpRequestPublishesUrlMethodAndStatus() throws Exception {
    try (PluginTestHarness harness =
        harness().config("httpclient", "slowThreshold", "0").install(new HttpClientPlugin())) {
      assertTrue(harness.isActive("httpclient"), "httpclient is on the test class path");
      harness.weave(HarnessHttpClient.class, HarnessFailingHttpClient.class);

      HttpGet request = new HttpGet("http://harness.local/orders");
      HttpContext noContext = null;
      try (CloseableHttpResponse response = new HarnessHttpClient().execute(request, noContext)) {
        assertEquals(200, response.getStatusLine().getStatusCode());
      }

      InterceptorEvent event = event("httpclient", "slow-http");
      assertNotNull(event, "a client call over the threshold must publish slow-http\n" + record());
      assertEquals("execute", event.getMethodName());
      assertEquals("http://harness.local/orders", event.getAttributes().get("url"));
      assertEquals("GET", event.getAttributes().get("httpMethod"));
      assertEquals("200", event.getAttributes().get("statusCode"));
    }
  }

  @Test
  void aFailingCallIsReportedAsAnError() throws Exception {
    try (PluginTestHarness harness = harness().install(new HttpClientPlugin())) {
      harness.weave(HarnessFailingHttpClient.class);

      HttpGet request = new HttpGet("http://harness.local/failing");
      HttpContext noContext = null;
      try {
        new HarnessFailingHttpClient().execute(request, noContext);
      } catch (java.io.IOException expected) {
        // The thrown exception is what the advice's onException sees.
      }

      assertNotNull(
          event("httpclient", "http-error"),
          "a failing client call must publish http-error\n" + record());
    }
  }
}
