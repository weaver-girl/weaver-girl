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
  void theFirstCompleteObjectInTheAnswerIsTheOneRead() {
    // The loose reader takes the first {...} span, so a model that quotes the prompt's example and
    // then answers a second object is read as the example. This is the documented shape: the
    // prompt asks for exactly one object and nothing else, and a second object is the model
    // disobeying, not a choice to honour. What the reader must not do is scan a field name out of
    // prose (the previous positional scan did), so a fenced single object is still read.
    String fenced = "```json\n{\"action\":\"LIST_HOOKS\"}\n```";
    assertEquals(Action.LIST_HOOKS, HookPrompt.parse(fenced).action());
  }

  @Test
  void aProseAnswerThatMerelyMentionsTheFieldIsNotAnAction() {
    String prose = "You could set action to ADD_HOOK, but no target class was named.";
    assertTrue(!HookPrompt.parse(prose).isPresent(), "prose must not become an action");
  }
}
