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
   * <p>Scanning is positional and deliberately tolerant of surrounding whitespace, but it never
   * evaluates or interpolates the text: every value is a plain string the applier then validates.
   */
  static Parsed parse(String answer) {
    if (answer == null) {
      return Parsed.empty();
    }
    String actionText = stringValue(answer, "action");
    if (actionText == null) {
      return Parsed.empty();
    }
    Action action;
    try {
      action = Action.valueOf(actionText.trim());
    } catch (IllegalArgumentException unknown) {
      return Parsed.empty();
    }
    Map<String, String> fields = new LinkedHashMap<>();
    putIfPresent(fields, "name", stringValue(answer, "name"));
    putIfPresent(fields, "pointcut", stringValue(answer, "pointcut"));
    putIfPresent(fields, "className", stringValue(answer, "className"));
    putIfPresent(fields, "fieldName", stringValue(answer, "fieldName"));
    putIfPresent(fields, "exceptionType", stringValue(answer, "exceptionType"));
    putIfPresent(fields, "note", stringValue(answer, "note"));
    return new Parsed(action, fields);
  }

  private static void putIfPresent(Map<String, String> fields, String key, String value) {
    if (value != null && !value.isEmpty()) {
      fields.put(key, value);
    }
  }

  /**
   * Finds the string value of the first {@code "key":"..."} pair. A value that is not a string (a
   * number, an object) yields null: the schema requires strings.
   */
  static String stringValue(String source, String key) {
    String quotedKey = "\"" + key + "\"";
    int keyAt = source.indexOf(quotedKey);
    if (keyAt < 0) {
      return null;
    }
    int colon = source.indexOf(':', keyAt + quotedKey.length());
    if (colon < 0) {
      return null;
    }
    int quote = skipWhitespace(source, colon + 1);
    if (quote < source.length() && source.charAt(quote) == '"') {
      return OpenAiCompatibleClient.readJsonString(source, quote);
    }
    return null;
  }

  private static int skipWhitespace(String source, int from) {
    int i = from;
    while (i < source.length() && Character.isWhitespace(source.charAt(i))) {
      i++;
    }
    return i;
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
