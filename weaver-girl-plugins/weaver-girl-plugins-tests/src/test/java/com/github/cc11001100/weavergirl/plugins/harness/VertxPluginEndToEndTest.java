package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.plugins.vertx.VertxPlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import weaverfixture.HarnessOkHttpLoopback;

/**
 * The Vert.x plugin, exercised against a real {@code HttpClientRequest}.
 *
 * <p>The defect this locks down is the join point itself. {@code HttpClientRequest.send(...)} is
 * eight <em>default</em> methods declared on the interface; the engine weaves methods a selected
 * class <em>declares</em>, and {@code HttpClientRequestImpl} declares {@code sendHead()} and the
 * {@code end(...)} overloads rather than an override of {@code send}. The plugin therefore matched
 * an interface method no loaded class declares and published nothing for a real request. It now
 * matches the implementation's own declared methods, and this test drives a real request through
 * them against a loopback server.
 *
 * <p>It also locks down the activation rule: the plugin used to name {@code
 * io.vertx.ext.web.RoutingContext} as its instrumented library, which lives in vertx-web — a
 * library an application with only vertx-core does not have. A core-only classpath therefore
 * switched the plugin off entirely. {@code instrumentedLibraries()} now accepts either half, and
 * {@code isActive} is asserted here against a core-only classpath.
 *
 * <p>The negative control repeats the request above a threshold it cannot reach and requires no
 * {@code slow-vertx}.
 */
class VertxPluginEndToEndTest extends HarnessSupport {

  @Test
  void aRealRequestPublishesSlowVertx() throws Exception {
    try (HarnessOkHttpLoopback server = HarnessOkHttpLoopback.start();
        PluginTestHarness harness =
            harness().config("vertx", "slowRequestThreshold", "0").install(new VertxPlugin())) {
      assertTrue(
          harness.isActive("vertx"),
          "vertx-core alone must activate the plugin; the old library check named a vertx-web "
              + "class that is absent here");

      harness.weave(
          Class.forName("io.vertx.core.http.impl.HttpClientRequestImpl"),
          Class.forName("io.vertx.core.http.impl.HttpClientRequestBase"));

      int status = sendRequest(server.root().getPort());
      assertEquals(200, status);

      InterceptorEvent event = eventOfMethod("vertx", "slow-vertx", "sendHead");
      assertNotNull(event, "a real request must publish slow-vertx\n" + record());
      assertEquals("HttpClientRequestImpl", event.getClassName());
    }
  }

  @Test
  void aRequestBelowTheThresholdPublishesNothing() throws Exception {
    try (HarnessOkHttpLoopback server = HarnessOkHttpLoopback.start();
        PluginTestHarness harness =
            harness()
                .config("vertx", "slowRequestThreshold", "100000")
                .install(new VertxPlugin())) {
      harness.weave(
          Class.forName("io.vertx.core.http.impl.HttpClientRequestImpl"),
          Class.forName("io.vertx.core.http.impl.HttpClientRequestBase"));

      assertEquals(200, sendRequest(server.root().getPort()));

      assertNull(
          event("vertx", "slow-vertx"),
          "a fast request must not publish slow-vertx\n" + record());
    }
  }

  /** Sends one GET to the loopback server and returns the status code. */
  private static int sendRequest(int port) throws InterruptedException {
    Vertx vertx = Vertx.vertx();
    try {
      HttpClient client = vertx.createHttpClient();
      CountDownLatch done = new CountDownLatch(1);
      int[] status = {-1};
      Throwable[] failure = {null};
      client
          .request(HttpMethod.GET, port, "127.0.0.1", "/")
          .onComplete(
          requestResult -> {
            if (requestResult.failed()) {
              failure[0] = requestResult.cause();
              done.countDown();
              return;
            }
            HttpClientRequest request = requestResult.result();
            request.sendHead();
            request
                .response()
                .onComplete(
                    responseResult -> {
                      if (responseResult.failed()) {
                        failure[0] = responseResult.cause();
                      } else {
                        status[0] = responseResult.result().statusCode();
                      }
                      done.countDown();
                    });
          });
      if (!done.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("the loopback request never completed");
      }
      if (failure[0] != null) {
        throw new IllegalStateException("the loopback request failed", failure[0]);
      }
      return status[0];
    } finally {
      vertx.close();
    }
  }
}
