package com.github.cc11001100.weavergirl.core.management;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.api.pointcut.PointcutPreviewResult;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code GET|POST /pointcuts/preview}: the endpoint answers the same question the service does,
 * with the JSON shape an operator or an AI needs — {@code matchedClasses}, {@code matchedMethods}
 * and the {@code wouldWeave} boolean — and a rejected expression as 400 with the parser's message
 * instead of an empty 200 that reads as "matches nothing".
 */
class PointcutPreviewEndpointTest {

  private static final String TARGET = "com.example.preview.PreviewTarget";

  private AgentApiServer server;
  private int port;

  @BeforeEach
  void setUp() throws Exception {
    // The endpoint reads the registry from InterceptorHolder, so installing one here is what makes
    // the "a competing live definition is named" case reachable over HTTP.
    DefaultInterceptorRegistry registry = new DefaultInterceptorRegistry();
    registry.register(
        new InterceptorDefinition(
            "live-any-target",
            new Pointcut(ClassMatcher.byName(TARGET), MethodMatcher.any()),
            new Interceptor() {},
            0));
    InterceptorHolder.setRegistry(registry);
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
    InterceptorHolder.setRegistry(null);
  }

  @Test
  void getAnswersMatchedClassesAndMethods() throws Exception {
    HttpResponse response =
        get("/pointcuts/preview?expression="
            + encode("execution(* " + TARGET + ".work(..))")
            + "&classes="
            + encode(TARGET));

    assertEquals(200, response.status, response.body);
    assertTrue(response.body.contains("\"matchedClasses\":[\"" + TARGET + "\"]"), response.body);
    assertTrue(response.body.contains("\"method\":\"work\""), response.body);
    assertTrue(response.body.contains("\"wouldWeave\":true"), response.body);
    assertTrue(response.body.contains("\"matchedMethods\":[{"), "the methods carry their details");
  }

  @Test
  void postAcceptsBothArrayAndCommaSeparatedClasses() throws Exception {
    String arrayBody =
        "{\"expression\":\"execution(* " + TARGET + ".marked(..))\",\"classes\":[\"" + TARGET + "\"]}";
    HttpResponse array = post("/pointcuts/preview", arrayBody);
    assertEquals(200, array.status, array.body);
    assertTrue(array.body.contains("\"method\":\"marked\""), array.body);
    assertTrue(array.body.contains("\"wouldWeave\":true"), array.body);

    String commaBody =
        "{\"expression\":\"execution(* " + TARGET + ".work(..))\",\"classes\":\"" + TARGET + "\"}";
    HttpResponse comma = post("/pointcuts/preview", commaBody);
    assertEquals(200, comma.status, comma.body);
    assertTrue(comma.body.contains("\"wouldWeave\":true"), comma.body);
  }

  @Test
  void aRejectedExpressionIs400WithTheParserMessage() throws Exception {
    HttpResponse response =
        post(
            "/pointcuts/preview",
            "{\"expression\":\"execution(:broken\",\"classes\":[\"" + TARGET + "\"]}");

    assertEquals(400, response.status, "a malformed expression must not look like an empty match");
    assertTrue(response.body.contains("\"error\""), response.body);
    assertTrue(response.body.contains("Invalid"), "the parser's own message is carried: " + response.body);
  }

  @Test
  void aMissingClassListIs400() throws Exception {
    HttpResponse response =
        post("/pointcuts/preview", "{\"expression\":\"within(" + TARGET + ")\"}");
    assertEquals(400, response.status, response.body);
    assertTrue(response.body.contains("classes"), response.body);
  }

  @Test
  void anUnsupportedMethodIs405() throws Exception {
    HttpResponse response = request("DELETE", "/pointcuts/preview", null);
    assertEquals(405, response.status, response.body);
  }

  @Test
  void aClassTheAgentNeverRewritesCarriesAnExcludedNote() throws Exception {
    HttpResponse response =
        get("/pointcuts/preview?expression=" + encode("within(java.lang.*)") + "&classes=java.lang.String");

    assertEquals(200, response.status, response.body);
    assertTrue(response.body.contains("\"wouldWeave\":false"), response.body);
    assertTrue(response.body.contains("\"status\":\"EXCLUDED\""), response.body);
  }

  @Test
  void theJsonRendererAgreesWithTheService() {
    PointcutPreviewResult result =
        PointcutPreviewService.preview(
            "within(" + TARGET + ")",
            Arrays.asList(TARGET),
            getClass().getClassLoader(),
            InterceptorHolder.getRegistry());
    String json = AgentApiServer.pointcutPreviewJson(result);
    assertTrue(json.contains("\"matchedClasses\":[\"" + TARGET + "\"]"), json);
    assertTrue(json.contains("\"wouldWeave\":true"), json);
    assertTrue(json.contains("\"matchedMethods\":[{"), json);
    assertTrue(json.contains("\"runtimeOnly\":false"), json);
  }

  private HttpResponse get(String path) throws Exception {
    return request("GET", path, null);
  }

  private HttpResponse post(String path, String body) throws Exception {
    return request("POST", path, body);
  }

  private HttpResponse request(String method, String path, String body) throws Exception {
    URL url = new URL("http://localhost:" + port + path);
    HttpURLConnection conn = (HttpURLConnection) url.openConnection();
    conn.setRequestMethod(method);
    conn.setConnectTimeout(3000);
    conn.setReadTimeout(3000);
    if (body != null) {
      conn.setDoOutput(true);
      conn.setRequestProperty("Content-Type", "application/json");
      try (OutputStream out = conn.getOutputStream()) {
        out.write(body.getBytes(StandardCharsets.UTF_8));
      }
    }
    int status = conn.getResponseCode();
    InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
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

  private static String encode(String value) {
    try {
      return java.net.URLEncoder.encode(value, "UTF-8");
    } catch (Exception impossible) {
      throw new IllegalStateException(impossible);
    }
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
