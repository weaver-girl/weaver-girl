package com.github.cc11001100.weavergirl.runtime.ai;

import com.github.cc11001100.weavergirl.api.ai.AiControlService.Action;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Tells the model exactly what it may answer, and parses that answer back into an {@link Action}
 * plus parameters.
 *
 * <p>The vocabulary is fixed and small on purpose. The model does not describe arbitrary code or a
 * pointcut language it invents; it fills a strict JSON skeleton whose {@code action} is one of the
 * enumerated names and whose {@code pointcut} is either an AspectJ expression the base already
 * parses ({@code PointcutParser}) or a field/catch selector the base's matchers already understand.
 * An answer outside this shape is rejected before anything touches the registry.
 *
 * @since 1.2.0
 */
final class HookPrompt {

  private HookPrompt() {}

  /** The current registered hook names, so the model can choose a valid REMOVE_HOOK target. */
  static String systemPrompt(String registeredNames) {
    return "You are the control plane of a Java bytecode hook agent. Turn a user instruction into "
        + "ONE action from this fixed vocabulary, and answer ONLY a single JSON object, no prose, "
        + "no markdown fences.\n"
        + "\n"
        + "Allowed actions and their required fields:\n"
        + "  {\"action\":\"ADD_HOOK\", \"name\":\"<short-id>\", "
        + "\"pointcut\":\"<aspectj expression>\", \"note\":\"<why>\"}\n"
        + "      pointcut must use the agent's own vocabulary, e.g. "
        + "\"execution(* com.example..Controller.*(..))\", \"within(com.example.service)\", "
        + "\"@annotation(com.example.Timed)\", \"subclassOf(javax.servlet.Servlet)\".\n"
        + "  {\"action\":\"ADD_FIELD_HOOK\", \"name\":\"<short-id>\", \"className\":\"<fqcn>\", "
        + "\"fieldName\":\"<field>\", \"note\":\"<why>\"}\n"
        + "  {\"action\":\"ADD_CATCH_HOOK\", \"name\":\"<short-id>\", \"pointcut\":\"<aspectj expression>\", "
        + "\"exceptionType\":\"<fq exception, e.g. java.io.IOException>\", \"note\":\"<why>\"}\n"
        + "  {\"action\":\"REMOVE_HOOK\", \"name\":\"<exact existing name>\"}\n"
        + "  {\"action\":\"LIST_HOOKS\"}\n"
        + "  {\"action\":\"STATUS\"}\n"
        + "\n"
        + "Rules: choose exactly one action. Use double quotes. Do not invent classes; if the "
        + "instruction does not name a class, infer the most plausible package from it or ask with "
        + "{\"action\":\"STATUS\",\"note\":\"need a target class\"}. Existing hooks: "
        + (registeredNames == null || registeredNames.isEmpty() ? "(none)" : registeredNames)
        + ".";
  }

  /**
   * Parses the model's answer into an action + fields. Returns an empty map (unknown action) when
   * the text does not carry a recognizable {@code "action"}.
   *
   * <p>The answer is read as one JSON object (through the API's tolerant reader, so a markdown
   * fence or a sentence around it is fine): a positional scan of the raw text would pick up an
   * {@code "action"} the model merely echoed from the prompt's example instead of the one it chose.
   */
  static Parsed parse(String answer) {
    if (answer == null) {
      return Parsed.empty();
    }
    Map<String, Object> fields;
    try {
      fields =
          com.github.cc11001100.weavergirl.api.ai.json.Json.parseObjectLoose(answer);
    } catch (com.github.cc11001100.weavergirl.api.ai.json.JsonException notJson) {
      return Parsed.empty();
    }
    String actionText =
        com.github.cc11001100.weavergirl.api.ai.json.Json.string(fields, "action");
    if (actionText == null) {
      return Parsed.empty();
    }
    Action action;
    try {
      action = Action.valueOf(actionText.trim());
    } catch (IllegalArgumentException unknown) {
      return Parsed.empty();
    }
    Map<String, String> carried = new LinkedHashMap<>();
    putIfPresent(carried, fields, "name");
    putIfPresent(carried, fields, "pointcut");
    putIfPresent(carried, fields, "className");
    putIfPresent(carried, fields, "fieldName");
    putIfPresent(carried, fields, "exceptionType");
    putIfPresent(carried, fields, "note");
    return new Parsed(action, carried);
  }

  private static void putIfPresent(
      Map<String, String> fields, Map<String, Object> source, String key) {
    String value =
        com.github.cc11001100.weavergirl.api.ai.json.Json.string(source, key);
    if (value != null && !value.isEmpty()) {
      fields.put(key, value);
    }
  }

  /** The parsed answer: an action and its string fields. */
  static final class Parsed {
    private final Action action;
    private final Map<String, String> fields;

    Parsed(Action action, Map<String, String> fields) {
      this.action = action;
      this.fields = fields;
    }

    static Parsed empty() {
      return new Parsed(null, new LinkedHashMap<>());
    }

    boolean isPresent() {
      return action != null;
    }

    Action action() {
      return action;
    }

    String field(String key) {
      return fields.get(key);
    }
  }
}
