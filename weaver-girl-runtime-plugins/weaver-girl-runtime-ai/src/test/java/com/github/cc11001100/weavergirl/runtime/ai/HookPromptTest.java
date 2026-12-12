package com.github.cc11001100.weavergirl.runtime.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.ai.AiControlService.Action;
import org.junit.jupiter.api.Test;

/** Parsing of the model's answer and of the chat-completion response, with no network. */
class HookPromptTest {

  @Test
  void parsesAnAddHookAnswer() {
    String answer =
        "{ \"action\": \"ADD_HOOK\", \"name\": \"slow-controller\", "
            + "\"pointcut\": \"execution(* com.example..Controller.*(..))\", "
            + "\"note\": \"observe controllers\" }";
    HookPrompt.Parsed parsed = HookPrompt.parse(answer);
    assertTrue(parsed.isPresent());
    assertEquals(Action.ADD_HOOK, parsed.action());
    assertEquals("slow-controller", parsed.field("name"));
    assertEquals("execution(* com.example..Controller.*(..))", parsed.field("pointcut"));
  }

  @Test
  void parsesACatchHookAnswer() {
    String answer =
        "{\"action\":\"ADD_CATCH_HOOK\",\"name\":\"io-fail\","
            + "\"pointcut\":\"within(com.example.service)\","
            + "\"exceptionType\":\"java.io.IOException\"}";
    HookPrompt.Parsed parsed = HookPrompt.parse(answer);
    assertEquals(Action.ADD_CATCH_HOOK, parsed.action());
    assertEquals("java.io.IOException", parsed.field("exceptionType"));
  }

  @Test
  void anUnknownActionIsNotPresent() {
    HookPrompt.Parsed parsed =
        HookPrompt.parse("{\"action\":\"DROP_DATABASE\"}");
    assertTrue(!parsed.isPresent(), "an action outside the vocabulary must be refused");
  }

  @Test
  void proseWithoutAnActionIsNotPresent() {
    assertTrue(!HookPrompt.parse("Sure! I can help with that.").isPresent());
    assertNull(HookPrompt.parse(null).action());
  }

  @Test
  void handlesEscapesInAStringValue() {
    HookPrompt.Parsed parsed =
        HookPrompt.parse("{\"action\":\"ADD_HOOK\",\"pointcut\":\"execution(* a\\\\b.m(..))\"}");
    // The pointcut contains a backslash escape; readJsonString must unescape it once.
    assertEquals("execution(* a\\b.m(..))", parsed.field("pointcut"));
  }

  @Test
  void extractsContentFromARealChatCompletionShape() {
    String response =
        "{\"id\":\"x\",\"object\":\"chat.completion\","
            + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":"
            + "\"{\\\"action\\\":\\\"STATUS\\\"}\"},"
            + "\"finish_reason\":\"stop\"}]}";
    assertEquals("{\"action\":\"STATUS\"}", OpenAiCompatibleClient.extractContent(response));
  }

  @Test
  void anErrorShapedResponseHasNoContent() {
    assertEquals(
        "",
        OpenAiCompatibleClient.extractContent("{\"error\":{\"message\":\"bad key\"}}"));
    assertEquals("", OpenAiCompatibleClient.extractContent(null));
  }
}
