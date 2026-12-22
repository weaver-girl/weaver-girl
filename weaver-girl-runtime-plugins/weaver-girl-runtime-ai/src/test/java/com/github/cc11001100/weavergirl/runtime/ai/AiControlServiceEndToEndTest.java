package com.github.cc11001100.weavergirl.runtime.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.ai.AiControlService;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * End to end through a fake OpenAI-compatible server: a natural-language instruction becomes one
 * chat request, the response is parsed into an action, and the action is applied to a real
 * {@link DefaultInterceptorRegistry}.
 */
class AiControlServiceEndToEndTest {

  private HttpServer llm;
  private InterceptorRegistry registry;

  @BeforeEach
  void setUp() throws Exception {
    registry = new DefaultInterceptorRegistry();
    InterceptorHolder.setRegistry(registry);
  }

  @AfterEach
  void tearDown() {
    if (llm != null) {
      llm.stop(0);
      llm = null;
    }
    com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.clear();
    InterceptorHolder.setRegistry(null);
    InterceptorHolder.setRetransformHook(null);
  }

  @Test
  void aRefusedHookNeverReachesTheRegistry() throws Exception {
    // A reviewer that refuses every proposal stands in for the governance plugin's audit rules.
    com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.AiHookReviewer refusing =
        new com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.AiHookReviewer() {
          @Override
          public String review(
              String hookName,
              String pointcut,
              String className,
              String fieldName,
              String adviceMode) {
            return "refused by the reviewer";
          }
        };
    assertTrue(com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.install(refusing));
    String endpoint =
        startLlm(
            "{\"action\":\"ADD_HOOK\",\"name\":\"refused-hook\","
                + "\"pointcut\":\"execution(* com.example..Controller.*(..))\"}");
    AiControlService service = new AiControlServiceImpl(endpoint, null, "m", 5000);

    AiControlService.Result result = service.handle("watch the controllers");

    assertTrue(!result.isSuccess(), "a reviewed-away hook must not be applied");
    assertTrue(result.getError().contains("refused"), result.getError());
    assertTrue(findByPrefix("refused-hook") == null, "nothing was registered");
  }

  @Test
  void aPassingReviewChangesNothing() throws Exception {
    com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.AiHookReviewer approving =
        new com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.AiHookReviewer() {
          @Override
          public String review(
              String hookName,
              String pointcut,
              String className,
              String fieldName,
              String adviceMode) {
            return null;
          }
        };
    assertTrue(com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.install(approving));
    String endpoint =
        startLlm(
            "{\"action\":\"ADD_HOOK\",\"name\":\"approved-hook\","
                + "\"pointcut\":\"execution(* com.example..Controller.*(..))\"}");
    AiControlService service = new AiControlServiceImpl(endpoint, null, "m", 5000);

    AiControlService.Result result = service.handle("watch the controllers");

    assertTrue(result.isSuccess(), result.getError());
    assertNotNull(findByPrefix("approved-hook"));
  }

  /** The value as the payload of a JSON string literal, quotes excluded. */
  private static String escape(String value) {
    String quoted = com.github.cc11001100.weavergirl.api.ai.json.Json.quote(value);
    return quoted.substring(1, quoted.length() - 1);
  }

  /** Starts a fake /v1/chat/completions that always answers {@code content}. */
  private String startLlm(final String content) throws Exception {
    llm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    llm.createContext(
        "/v1/chat/completions",
        exchange -> {
          byte[] body =
              ("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\""
                      + escape(content)
                      + "\"}}]}")
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
          }
        });
    llm.start();
    return "http://127.0.0.1:" + llm.getAddress().getPort() + "/v1/chat/completions";
  }

  @Test
  void anInstructionBecomesARegisteredHook() throws Exception {
    String endpoint =
        startLlm(
            "{\"action\":\"ADD_HOOK\",\"name\":\"ai-controller-hook\","
                + "\"pointcut\":\"execution(* com.example..Controller.*(..))\"}");
    AiControlService service = new AiControlServiceImpl(endpoint, "sk-test", "m", 5000);

    AiControlService.Result result =
        service.handle("watch every method of all controllers under com.example");

    assertTrue(result.isSuccess(), "the instruction must be applied: " + result.getError());
    assertEquals("ADD_HOOK", result.getAction());
    InterceptorDefinition def = findByPrefix("ai-controller-hook");
    assertNotNull(def, "the hook must be registered under the model's name");
    assertEquals(
        com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition.AdviceMode.STANDARD,
        def.getAdviceMode());
  }

  @Test
  void aRemoveHookInstructionUnregisters() throws Exception {
    registry.register(
        new InterceptorDefinition(
            "preexisting",
            new com.github.cc11001100.weavergirl.api.pointcut.Pointcut(
                com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.any(),
                com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.any()),
            new com.github.cc11001100.weavergirl.api.interceptor.Interceptor() {}));
    String endpoint = startLlm("{\"action\":\"REMOVE_HOOK\",\"name\":\"preexisting\"}");
    AiControlService service = new AiControlServiceImpl(endpoint, null, "m", 5000);

    AiControlService.Result result = service.handle("remove the preexisting hook");

    assertTrue(result.isSuccess(), result.getError());
    assertTrue(findByPrefix("preexisting") == null, "the hook must be gone");
  }

  @Test
  void aModelAnswerWithAnUnknownActionIsRefused() throws Exception {
    String endpoint = startLlm("{\"action\":\"EXFILTRATE_SECRETS\"}");
    AiControlService service = new AiControlServiceImpl(endpoint, null, "m", 5000);

    AiControlService.Result result = service.handle("do something bad");

    assertTrue(!result.isSuccess(), "an action outside the vocabulary must not run");
    assertTrue(findByPrefix("ai-hook-") == null);
  }

  @Test
  void aMalformedPointcutFromTheModelIsReportedNotApplied() throws Exception {
    String endpoint =
        startLlm(
            "{\"action\":\"ADD_HOOK\",\"name\":\"bad\","
                + "\"pointcut\":\"execution(!!not a pointcut!!)\"}");
    AiControlService service = new AiControlServiceImpl(endpoint, null, "m", 5000);

    AiControlService.Result result = service.handle("add a broken hook");
    assertTrue(!result.isSuccess(), "the base must refuse a pointcut it cannot parse");
  }

  @Test
  void aDisabledServiceRejectsACommand() {
    AiControlService service = new AiControlServiceImpl(null, "sk", "m", 5000);
    assertTrue(!service.isEnabled());
    AiControlService.Result result = service.handle("do it");
    assertTrue(!result.isSuccess());
  }

  private InterceptorDefinition findByPrefix(String name) {
    for (InterceptorDefinition definition : registry.getAllDefinitions()) {
      if (definition.getName().equals(name)) {
        return definition;
      }
    }
    return null;
  }
}
