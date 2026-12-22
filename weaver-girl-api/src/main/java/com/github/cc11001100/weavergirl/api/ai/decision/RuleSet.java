package com.github.cc11001100.weavergirl.api.ai.decision;

import com.github.cc11001100.weavergirl.api.ai.json.Json;
import com.github.cc11001100.weavergirl.api.ai.json.JsonException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A declarative rule set: the JEV-style discriminator expressed as data, so a rule pack can be
 * configured without compiling a plugin.
 *
 * <p>A deployment writes one JSON document (or a plugin property) with rules over the subject's
 * signals:
 *
 * <pre>
 * {
 *   "name": "iast-triage",
 *   "baseScore": 0.0,
 *   "confirmedAt": 0.7,
 *   "suspiciousAt": 0.4,
 *   "deferWhenNoSignal": true,
 *   "rules": [
 *     {"weight": 0.4, "signal": "taint.sink", "equals": true, "reason": "reaches a sink"},
 *     {"weight": 0.3, "signal": "reachableFromSource", "equals": true, "reason": "reachable"},
 *     {"weight": 0.2, "signal": "severity", "in": ["HIGH", "CRITICAL"], "reason": "high severity"},
 *     {"weight": -0.5, "signal": "sanitized", "equals": true, "reason": "sanitised"}
 *   ]
 * }
 * </pre>
 *
 * <p>Each rule fires — contributing its weight and its reason — when its predicate holds for the
 * subject. A predicate is one of {@code equals}, {@code notEquals}, {@code contains}, {@code in},
 * {@code numericAtLeast}, {@code numericAtMost} or {@code present}. Values are compared as text
 * where the predicate is textual, and as numbers where it is numeric. A subject that lacks the
 * signal never satisfies a positive predicate; {@code present} asserts the key exists.
 *
 * <p>Nothing here evaluates the document as code, and every failure (bad JSON, an unknown
 * predicate) is an {@link IllegalArgumentException} at parse time — a mis-typed rule is refused
 * when it is loaded, not silently ignored at every judgement.
 *
 * @since 1.2.0
 */
public final class RuleSet {

  /** Names of the predicates a rule may use. */
  public static final String[] PREDICATES = {
    "equals", "notEquals", "contains", "in", "numericAtLeast", "numericAtMost", "present"
  };

  private final String name;
  private final double baseScore;
  private final double confirmedAt;
  private final double suspiciousAt;
  private final boolean deferWhenNoSignal;
  private final List<Rule> rules;

  private RuleSet(
      String name,
      double baseScore,
      double confirmedAt,
      double suspiciousAt,
      boolean deferWhenNoSignal,
      List<Rule> rules) {
    this.name = name;
    this.baseScore = baseScore;
    this.confirmedAt = confirmedAt;
    this.suspiciousAt = suspiciousAt;
    this.deferWhenNoSignal = deferWhenNoSignal;
    this.rules = rules;
  }

  /**
   * Parses a rule set from its JSON document.
   *
   * @param json the document
   * @return the rule set
   * @throws IllegalArgumentException when the document is not a rule set, or a rule is malformed
   */
  public static RuleSet parse(String json) {
    if (json == null || json.trim().isEmpty()) {
      throw new IllegalArgumentException("a rule set needs a JSON document");
    }
    Map<String, Object> document;
    try {
      document = Json.parseObjectLoose(json);
    } catch (JsonException badDocument) {
      throw new IllegalArgumentException("the rule set is not JSON: " + badDocument.getMessage());
    }
    return fromFields(document);
  }

  /**
   * Builds a rule set from already-parsed fields (a plugin property, a YAML mapping).
   *
   * @param document the fields
   * @return the rule set
   * @throws IllegalArgumentException when a required field is missing or a rule is malformed
   */
  public static RuleSet fromFields(Map<String, Object> document) {
    String name = Json.string(document, "name");
    if (name == null || name.trim().isEmpty()) {
      throw new IllegalArgumentException("a rule set needs a name");
    }
    double confirmedAt = Json.number(document, "confirmedAt", 1.0);
    double suspiciousAt = Json.number(document, "suspiciousAt", confirmedAt);
    if (suspiciousAt > confirmedAt) {
      throw new IllegalArgumentException(
          "suspiciousAt (" + suspiciousAt + ") must not exceed confirmedAt (" + confirmedAt + ")");
    }
    List<Rule> rules = new ArrayList<>();
    Object rulesValue = Json.get(document, "rules");
    if (rulesValue == null) {
      throw new IllegalArgumentException("a rule set needs a 'rules' list");
    }
    if (rulesValue instanceof List) {
      for (Object element : (List<?>) rulesValue) {
        if (!(element instanceof Map)) {
          throw new IllegalArgumentException("every rule must be a JSON object");
        }
        try {
          rules.add(ruleOf(Json.asObject(element)));
        } catch (JsonException notAnObject) {
          throw new IllegalArgumentException("every rule must be a JSON object");
        }
      }
    }
    if (rules.isEmpty()) {
      throw new IllegalArgumentException("a rule set needs at least one rule");
    }
    return new RuleSet(
        name.trim(),
        Json.number(document, "baseScore", 0.0),
        confirmedAt,
        suspiciousAt,
        Json.bool(document, "deferWhenNoSignal", false),
        rules);
  }

  private static Rule ruleOf(Map<String, Object> fields) {
    double weight = Json.number(fields, "weight", 0.0);
    String signal = Json.string(fields, "signal");
    if (signal == null || signal.trim().isEmpty()) {
      throw new IllegalArgumentException("a rule needs a 'signal'");
    }
    String predicate = null;
    Object expected = null;
    for (String candidate : PREDICATES) {
      // A present key is a declared predicate even when its value is false/0/empty; only a
      // missing key is absent. get() cannot tell those apart, so containsKey is used here.
      if (!containsKey(fields, candidate)) {
        continue;
      }
      Object value = Json.get(fields, candidate);
      {
        if (predicate != null) {
          throw new IllegalArgumentException(
              "a rule names two predicates (" + predicate + ", " + candidate + ")");
        }
        predicate = candidate;
        expected = value;
      }
    }
    if (predicate == null) {
      throw new IllegalArgumentException(
          "a rule needs one of the predicates " + java.util.Arrays.toString(PREDICATES)
              + " on signal '" + signal + "'");
    }
    String reason = Json.string(fields, "reason");
    return new Rule(weight, signal.trim(), predicate, expected, reason);
  }

  /** Case-insensitive key presence: a false/0/empty value still counts as declared. */
  private static boolean containsKey(Map<String, Object> fields, String key) {
    for (String actual : fields.keySet()) {
      if (actual != null && actual.equalsIgnoreCase(key)) {
        return true;
      }
    }
    return false;
  }

  // ===== accessors =====

  /** @return the engine name */
  public String name() {
    return name;
  }

  /** @return the score before any rule fires */
  public double baseScore() {
    return baseScore;
  }

  /** @return the score at or above which the verdict is CONFIRMED */
  public double confirmedAt() {
    return confirmedAt;
  }

  /** @return the score at or above which the verdict is SUSPICIOUS */
  public double suspiciousAt() {
    return suspiciousAt;
  }

  /** @return whether a subject no rule scored on defers to the next engine */
  public boolean deferWhenNoSignal() {
    return deferWhenNoSignal;
  }

  /**
   * The rules, each captured as a {@link SignalRuleEngine.SignalRule} so the declarative set can
   * be used by the same engine a product's code-built rules use.
   *
   * @return the rules
   */
  public List<SignalRuleEngine.SignalRule> signalRules() {
    List<SignalRuleEngine.SignalRule> compiled = new ArrayList<>(rules.size());
    for (Rule rule : rules) {
      compiled.add(rule.asSignalRule());
    }
    return compiled;
  }

  /**
   * Builds the deterministic engine for this rule set — the floor of a pipeline, or a
   * plugin-contributed engine added ahead of it.
   *
   * @return the engine
   */
  public SignalRuleEngine engine() {
    return new SignalRuleEngine(
        name, baseScore, confirmedAt, suspiciousAt, signalRules(), deferWhenNoSignal);
  }

  // ===== one rule =====

  /** One parsed rule. */
  private static final class Rule {

    private final double weight;
    private final String signal;
    private final String predicate;
    private final Object expected;
    private final String reason;

    Rule(double weight, String signal, String predicate, Object expected, String reason) {
      this.weight = weight;
      this.signal = signal;
      this.predicate = predicate;
      this.expected = expected;
      this.reason = reason;
    }

    boolean firesOn(Subject subject) {
      Object actual = subject.getSignals().get(signal);
      if (actual == null) {
        return false;
      }
      if ("present".equals(predicate)) {
        return true;
      }
      if ("in".equals(predicate)) {
        if (!(expected instanceof List)) {
          return false;
        }
        for (Object candidate : (List<?>) expected) {
          if (same(actual, candidate)) {
            return true;
          }
        }
        return false;
      }
      if ("numericAtLeast".equals(predicate) || "numericAtMost".equals(predicate)) {
        double left = number(actual);
        double right = number(expected);
        if (Double.isNaN(left) || Double.isNaN(right)) {
          return false;
        }
        return "numericAtLeast".equals(predicate) ? left >= right : left <= right;
      }
      if ("equals".equals(predicate)) {
        return same(actual, expected);
      }
      if ("notEquals".equals(predicate)) {
        return !same(actual, expected);
      }
      if ("contains".equals(predicate)) {
        return String.valueOf(actual).contains(String.valueOf(expected));
      }
      return false;
    }

    SignalRuleEngine.SignalRule asSignalRule() {
      final Rule self = this;
      return new SignalRuleEngine.SignalRule() {
        @Override
        public double weight(Subject subject) {
          return self.firesOn(subject) ? self.weight : 0.0;
        }

        @Override
        public String reason(Subject subject) {
          return self.firesOn(subject) ? self.reason : null;
        }
      };
    }

    /** Text equality that treats a boolean's text and a number's text the same either way. */
    private static boolean same(Object left, Object right) {
      if (left == null || right == null) {
        return false;
      }
      if (left instanceof Number && right instanceof Number) {
        return ((Number) left).doubleValue() == ((Number) right).doubleValue();
      }
      if (left instanceof Boolean || right instanceof Boolean) {
        return String.valueOf(left).equalsIgnoreCase(String.valueOf(right));
      }
      return String.valueOf(left).trim().equals(String.valueOf(right).trim());
    }

    /** A number from a Number or a numeric string, or NaN when it is not numeric. */
    private static double number(Object value) {
      if (value instanceof Number) {
        return ((Number) value).doubleValue();
      }
      if (value instanceof String) {
        try {
          return Double.parseDouble(((String) value).trim());
        } catch (NumberFormatException notANumber) {
          return Double.NaN;
        }
      }
      return Double.NaN;
    }
  }

  @Override
  public String toString() {
    return "RuleSet{name="
        + name
        + ", rules="
        + rules.size()
        + ", confirmedAt="
        + confirmedAt
        + ", suspiciousAt="
        + suspiciousAt
        + ", deferWhenNoSignal="
        + deferWhenNoSignal
        + "}";
  }
}
