package com.github.cc11001100.weavergirl.core.management;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.ai.AiControlService;
import com.github.cc11001100.weavergirl.api.plugin.PluginServices;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code POST /ai/command}: the endpoint looks the {@link AiControlService} up from
 * {@link PluginServices} by interface and reports the result. The service here is a core-local
 * stub, so this test exercises the HTTP wiring (routing, body parse, status codes) without
 * depending on the runtime-ai plugin (which would be a module cycle).
 */
class AgentAiCommandEndpointTest {

  private AgentApiServer server;
  private int port;
  private AiControlService stub;

  @BeforeEach
  void setUp() throws Exception {
    try (ServerSocket ss = new ServerSocket(0)) {
      port = ss.getLocalPort();
    }
    server = new AgentApiServer(port);
    server.start();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop();
    }
    if (stub != null) {
      PluginServices.unregister(stub);
      stub = null;
    }
    PluginServices.clear();
  }

  @Test
  void withoutAServiceTheEndpointAnswers503() throws Exception {
    HttpResponse response = post("/ai/command", "{\"instruction\":\"do a thing\"}");
    assertEquals(503, response.status, "no AI capability means 503, not a silent no-op");
  }

  @Test
  void aMissingInstructionIs400() throws Exception {
    registerStub(true);
    HttpResponse response = post("/ai/command", "{}");
    assertEquals(400, response.status);
  }

  @Test
  void aSuccessfulCommandAnswers200WithAResult() throws Exception {
    registerStub(true);
    HttpResponse response =
        post("/ai/command", "{\"instruction\":\"watch all controllers\"}");
    assertEquals(200, response.status, response.body);
    assertTrue(response.body.contains("\"success\":true"), response.body);
    assertTrue(response.body.contains("\"action\":\"ADD_HOOK\""), response.body);
  }

  @Test
  void aRefusedCommandAnswers400WithTheReason() throws Exception {
    registerStub(true);
    HttpResponse response = post("/ai/command", "{\"instruction\":\"remove nothing\"}");
    assertEquals(400, response.status, "a failed action is a 400 carrying the reason");
    assertTrue(response.body.contains("\"success\":false"), response.body);
  }

  @Test
  void aGetIs405() throws Exception {
    registerStub(true);
    HttpResponse response = request("GET", "/ai/command", null);
    assertEquals(405, response.status);
  }

  @Test
  void theDecisionsEndpointReportsWhatTheFacadeJudged() throws Exception {
    com.github.cc11001100.weavergirl.api.ai.AiServices.clearAudit();
    com.github.cc11001100.weavergirl.api.ai.AiServices.install(
        null,
        new com.github.cc11001100.weavergirl.api.ai.decision.DecisionPipeline(
            new com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine(
                "records-floor", 0.0, 0.5, 0.1, null)));
    com.github.cc11001100.weavergirl.api.ai.AiSupport.judgeAs(
        "triage",
        com.github.cc11001100.weavergirl.api.ai.decision.Subject.builder()
            .id("finding-1")
            .category("sql-injection")
            .build());
    HttpResponse response = request("GET", "/ai/decisions", null);
    assertEquals(200, response.status, response.body);
    assertTrue(response.body.contains("\"count\":1"), response.body);
    assertTrue(response.body.contains("\"requester\":\"triage\""), response.body);
    assertTrue(response.body.contains("\"category\":\"sql-injection\""), response.body);
    assertTrue(response.body.contains("\"engine\":\"records-floor\""), response.body);
    // A payload is never part of the record; there is only the id and the category.
    assertTrue(!response.body.contains("payload"));

    HttpResponse refused = request("POST", "/ai/decisions", "{}");
    assertEquals(405, refused.status);
  }

  @Test
  void theAiSwitchIsReadAndFlipped() throws Exception {
    com.github.cc11001100.weavergirl.api.ai.AiServices.setEnabled(true);
    HttpResponse before = request("GET", "/ai/state", null);
    assertEquals(200, before.status, before.body);
    assertTrue(before.body.contains("\"enabled\":true"), before.body);

    HttpResponse off = post("/ai/state", "{\"enabled\":false}");
    assertEquals(200, off.status, off.body);
    assertTrue(off.body.contains("\"enabled\":false"), off.body);
    assertTrue(!com.github.cc11001100.weavergirl.api.ai.AiServices.isEnabled(), "the switch must take effect");

    HttpResponse bad = post("/ai/state", "{\"enabled\":\"maybe\"}");
    assertEquals(400, bad.status);
    HttpResponse getPost = request("DELETE", "/ai/state", null);
    assertEquals(405, getPost.status);

    post("/ai/state", "{\"enabled\":true}");
    assertTrue(com.github.cc11001100.weavergirl.api.ai.AiServices.isEnabled());
  }

  private void registerStub(final boolean enabled) {
    stub =
        new AiControlService() {
          @Override
          public boolean isEnabled() {
            return enabled;
          }

          @Override
          public Result handle(String instruction) {
            if (instruction.contains("remove")) {
              return Result.failed("REMOVE_HOOK", "no such hook");
            }
            return Result.ok("ADD_HOOK", "registered", "detail", null);
          }
        };
    PluginServices.register(AiControlService.class, stub);
  }

  private HttpResponse post(String path, String body) throws Exception {
    return request("POST", path, body);
  }

  private HttpResponse request(String method, String path, String body) throws Exception {
    URL url = new URL("http://localhost:" + port + path);
    HttpURLConnection conn = (HttpURLConnection) url.openConnection();
    conn.setRequestMethod(method);
    conn.setConnectTimeout(2000);
    conn.setReadTimeout(2000);
    if (body != null) {
      conn.setDoOutput(true);
      conn.setRequestProperty("Content-Type", "application/json");
      try (OutputStream out = conn.getOutputStream()) {
        out.write(body.getBytes(StandardCharsets.UTF_8));
      }
    }
    int status = conn.getResponseCode();
    java.io.InputStream in =
        status >= 400 ? conn.getErrorStream() : conn.getInputStream();
    StringBuilder sb = new StringBuilder();
    if (in != null) {
      try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, "UTF-8"))) {
        String line;
        while ((line = reader.readLine()) != null) {
          sb.append(line);
        }
      }
    }
    return new HttpResponse(status, sb.toString());
  }

  private static final class HttpResponse {
    final int status;
    final String body;

    HttpResponse(int status, String body) {
      this.status = status;
      this.body = body;
    }
  }
}
