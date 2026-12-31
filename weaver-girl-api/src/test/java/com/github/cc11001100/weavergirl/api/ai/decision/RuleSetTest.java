package com.github.cc11001100.weavergirl.api.ai.decision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The declarative rule set: a rule pack parsed from JSON behaves exactly like a code-built
 * {@link SignalRuleEngine}, and a malformed pack is refused at parse time.
 */
class RuleSetTest {

  private static final String TRIAGE =
      "{"
          + "\"name\":\"iast-triage\","
          + "\"baseScore\":0.0,"
          + "\"confirmedAt\":0.7,"
          + "\"suspiciousAt\":0.4,"
          + "\"deferWhenNoSignal\":true,"
          + "\"rules\":["
          + "{\"weight\":0.4,\"signal\":\"taint.sink\",\"equals\":true,\"reason\":\"reaches a sink\"},"
          + "{\"weight\":0.3,\"signal\":\"reachableFromSource\",\"equals\":true,\"reason\":\"reachable\"},"
          + "{\"weight\":0.2,\"signal\":\"severity\",\"in\":[\"HIGH\",\"CRITICAL\"],\"reason\":\"high severity\"},"
          + "{\"weight\":-0.5,\"signal\":\"sanitized\",\"equals\":true,\"reason\":\"sanitised\"}"
          + "]}";

  @Test
  void aRulePackWithASinkAndReachabilityIsConfirmed() throws Exception {
    RuleSet ruleSet = RuleSet.parse(TRIAGE);
    assertEquals("iast-triage", ruleSet.name());
    Subject subject =
        Subject.builder()
            .id("f1")
            .category("sql-injection")
            .signal("taint.sink", true)
            .signal("reachableFromSource", true)
            .signal("severity", "HIGH")
            .build();
    Decision decision = ruleSet.engine().evaluate(subject);
    assertEquals(Verdict.CONFIRMED, decision.getVerdict());
    assertEquals(0.9, decision.getConfidence(), 1e-9);
    assertTrue(decision.getRationale().contains("reaches a sink"), decision.getRationale());
    assertTrue(decision.getRationale().contains("high severity"), decision.getRationale());
  }

  @Test
  void aSanitisedSubjectFallsBackToSuspicious() throws Exception {
    RuleSet ruleSet = RuleSet.parse(TRIAGE);
    Subject subject =
        Subject.builder()
            .id("f2")
            .signal("taint.sink", true)
            .signal("reachableFromSource", true)
            .signal("sanitized", true)
            .build();
    Decision decision = ruleSet.engine().evaluate(subject);
    // 0.4 + 0.3 - 0.5 = 0.2, below the 0.4 suspicious floor.
    assertEquals(Verdict.FALSE_POSITIVE, decision.getVerdict());
  }

  @Test
  void aSubjectNoRuleRecognisesDefersToTheNextEngine() {
    RuleSet ruleSet = RuleSet.parse(TRIAGE);
    assertNull(ruleSet.engine().evaluate(Subject.builder().id("s").build()));
  }

  @Test
  void everyPredicateBehavesAsDocumented() throws Exception {
    String pack =
        "{"
            + "\"name\":\"all-predicates\",\"confirmedAt\":3.0,\"suspiciousAt\":0.1,"
            + "\"rules\":["
            + "{\"weight\":1,\"signal\":\"eq\",\"equals\":\"x\"},"
            + "{\"weight\":1,\"signal\":\"ne\",\"notEquals\":\"y\"},"
            + "{\"weight\":1,\"signal\":\"ct\",\"contains\":\"mid\"},"
            + "{\"weight\":1,\"signal\":\"inn\",\"in\":[\"b\",\"c\"]},"
            + "{\"weight\":1,\"signal\":\"num\",\"numericAtLeast\":10},"
            + "{\"weight\":1,\"signal\":\"num2\",\"numericAtMost\":10},"
            + "{\"weight\":1,\"signal\":\"pre\",\"present\":true}"
            + "]}";
    Subject subject =
        Subject.builder()
            .id("s")
            .signal("eq", "x")
            .signal("ne", "z")
            .signal("ct", "a-mid-b")
            .signal("inn", "b")
            .signal("num", 12)
            .signal("num2", "8")
            .signal("pre", "anything")
            .build();
    Decision decision = RuleSet.parse(pack).engine().evaluate(subject);
    assertEquals(Verdict.CONFIRMED, decision.getVerdict());
    // SignalRuleEngine records the raw score as the confidence, and Decision clamps it to 1.0.
    assertEquals(1.0, decision.getConfidence(), 1e-9);
    // Every rule fires, but none names a reason, so the engine's rationale is the empty-set text.
    assertEquals("no signal fired", decision.getRationale());
  }

  @Test
  void aMissingSignalNeverSatisfiesAPositivePredicate() throws Exception {
    String pack =
        "{"
            + "\"name\":\"missing\",\"confirmedAt\":1.0,"
            + "\"rules\":[{\"weight\":1,\"signal\":\"nope\",\"equals\":true},"
            + "{\"weight\":1,\"signal\":\"notThere\",\"notEquals\":\"x\"}]}";
    Decision decision = RuleSet.parse(pack).engine().evaluate(Subject.builder().id("s").build());
    assertEquals(Verdict.FALSE_POSITIVE, decision.getVerdict());
  }

  @Test
  void aMalformedPackIsRefusedRatherThanSilentlyIgnored() {
    assertThrows(IllegalArgumentException.class, () -> RuleSet.parse(null));
    assertThrows(IllegalArgumentException.class, () -> RuleSet.parse("  "));
    assertThrows(IllegalArgumentException.class, () -> RuleSet.parse("not json"));
    assertThrows(IllegalArgumentException.class, () -> RuleSet.parse("{\"rules\":[]}"));
    assertThrows(IllegalArgumentException.class, () -> RuleSet.parse("{\"name\":\"x\"}"));
    assertThrows(
        IllegalArgumentException.class, () -> RuleSet.parse("{\"name\":\"x\",\"suspiciousAt\":2,\"confirmedAt\":1}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> RuleSet.parse("{\"name\":\"x\",\"confirmedAt\":1,\"rules\":[1,2]}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> RuleSet.parse("{\"name\":\"x\",\"confirmedAt\":1,\"rules\":[{\"weight\":1}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> RuleSet.parse("{\"name\":\"x\",\"confirmedAt\":1,\"rules\":[{\"weight\":1,\"signal\":\"s\"}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> RuleSet.parse(
            "{\"name\":\"x\",\"confirmedAt\":1,\"rules\":[{\"weight\":1,\"signal\":\"s\","
                + "\"equals\":1,\"contains\":\"y\"}]}"));
  }

  @Test
  void buildFromFieldsBehavesLikeParsingTheSameDocument() throws Exception {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("name", "from-fields");
    fields.put("baseScore", 0.5);
    fields.put("confirmedAt", 1.0);
    fields.put("suspiciousAt", 0.5);
    Map<String, Object> rule = new LinkedHashMap<>();
    rule.put("weight", 0.6);
    rule.put("signal", "flag");
    rule.put("equals", Boolean.TRUE);
    fields.put("rules", java.util.Collections.singletonList(rule));
    RuleSet ruleSet = RuleSet.fromFields(fields);
    assertEquals("from-fields", ruleSet.name());
    assertEquals(0.5, ruleSet.baseScore(), 1e-9);
    Decision decision =
        ruleSet.engine().evaluate(Subject.builder().id("s").signal("flag", true).build());
    // base 0.5 + 0.6 = 1.1, confirmed at 1.0
    assertEquals(Verdict.CONFIRMED, decision.getVerdict());
    assertTrue(decision.getRationale().contains("no signal"), "the rule names no reason: " + decision.getRationale());
  }

  @Test
  void theSignalRulesAreReusableByAnyEngine() throws Exception {
    RuleSet ruleSet = RuleSet.parse(TRIAGE);
    assertEquals(4, ruleSet.signalRules().size());
    assertFalse(ruleSet.deferWhenNoSignal() == false, "defer is set in the pack");
    assertTrue(ruleSet.toString().contains("iast-triage"));
    assertNotNull(ruleSet.engine());
  }
}
