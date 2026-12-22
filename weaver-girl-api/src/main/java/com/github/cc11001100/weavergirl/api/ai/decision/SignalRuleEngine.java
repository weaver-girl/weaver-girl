package com.github.cc11001100.weavergirl.api.ai.decision;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A deterministic decision engine built from feature-supplied
 * {@link SignalRule}s.
 *
 * <p>It scores a subject on the signals its rules recognise and maps the total to a
 * {@link Verdict} — the JEV-style "discriminator" idea reduced to auditable, reproducible rules
 * over a subject's signals. No network, no training corpus, no randomness: the same subject always
 * gets the same verdict, which is what makes it a safe floor for {@link DecisionPipeline}.
 *
 * <p>This engine is generic: the base knows nothing about vulnerabilities, hooks or spans. The
 * feature that owns a decision domain (triage, hook gating, runbook selection) hands in its rules,
 * a base score and its thresholds. A score at or above {@code confirmedAt} is {@link
 * Verdict#CONFIRMED}; at or above {@code suspiciousAt} is {@link Verdict#SUSPICIOUS}; anything
 * below is {@link Verdict#FALSE_POSITIVE}.
 *
 * @since 1.2.0
 */
public final class SignalRuleEngine implements DecisionEngine {

  /**
   * One rule: when it applies to a subject, it contributes a weight and a reason.
   *
   * <p>A positive weight pushes toward {@link Verdict#CONFIRMED}; a negative weight is a penalty
   * pushing toward {@link Verdict#FALSE_POSITIVE}. A rule that does not apply returns 0 and no
   * reason.
   */
  public interface SignalRule {

    /**
     * The weight this rule adds for {@code subject}.
     *
     * @param subject the subject being judged
     * @return the signed weight, or 0 when the rule does not apply
     */
    double weight(Subject subject);

    /**
     * A short reason recorded when the rule fires, or null when it does not apply.
     *
     * @param subject the subject being judged
     * @return the reason, or null
     */
    String reason(Subject subject);
  }

  private final String name;
  private final double baseScore;
  private final double confirmedAt;
  private final double suspiciousAt;
  private final List<SignalRule> rules;
  private final boolean deferWhenNoSignal;

  /**
   * Creates an engine.
   *
   * @param name a stable engine name
   * @param baseScore the score before any rule fires; normally 0
   * @param confirmedAt the score at or above which the verdict is {@link Verdict#CONFIRMED}
   * @param suspiciousAt the score at or above which the verdict is {@link Verdict#SUSPICIOUS};
   *     should not exceed {@code confirmedAt}
   * @param rules the feature's rules; may be null or empty
   */
  public SignalRuleEngine(
      String name,
      double baseScore,
      double confirmedAt,
      double suspiciousAt,
      List<SignalRule> rules) {
    this(name, baseScore, confirmedAt, suspiciousAt, rules, false);
  }

  /**
   * Creates an engine, optionally deferring subjects no rule recognised.
   *
   * <p>{@code deferWhenNoSignal} is for a plugin-contributed rule set inside a shared pipeline: the
   * plugin knows its own domain, not every subject the pipeline sees, so a subject none of its
   * rules fired on should reach the next engine (the model, or the deterministic floor) instead of
   * being answered "false positive" by rules that never looked at it.
   *
   * @param name a stable engine name
   * @param baseScore the score before any rule fires; normally 0
   * @param confirmedAt the score at or above which the verdict is {@link Verdict#CONFIRMED}
   * @param suspiciousAt the score at or above which the verdict is {@link Verdict#SUSPICIOUS}
   * @param rules the feature's rules; may be null or empty
   * @param deferWhenNoSignal whether a subject no rule scored on yields null instead of a verdict
   */
  public SignalRuleEngine(
      String name,
      double baseScore,
      double confirmedAt,
      double suspiciousAt,
      List<SignalRule> rules,
      boolean deferWhenNoSignal) {
    this.name = name;
    this.baseScore = baseScore;
    this.confirmedAt = confirmedAt;
    this.suspiciousAt = suspiciousAt;
    this.rules =
        rules == null ? Collections.<SignalRule>emptyList() : new ArrayList<>(rules);
    this.deferWhenNoSignal = deferWhenNoSignal;
  }

  @Override
  public String name() {
    return name;
  }

  @Override
  public boolean available() {
    return true;
  }

  @Override
  public Decision evaluate(Subject subject) {
    double score = baseScore;
    List<String> reasons = new ArrayList<>();
    int fired = 0;
    for (SignalRule rule : rules) {
      double weight = rule.weight(subject);
      if (weight != 0.0) {
        score += weight;
        fired++;
        String reason = rule.reason(subject);
        if (reason != null) {
          reasons.add(reason);
        }
      }
    }
    if (deferWhenNoSignal && fired == 0) {
      // Outside this rule set's domain: let the next engine in the pipeline decide.
      return null;
    }
    Verdict verdict;
    if (score >= confirmedAt) {
      verdict = Verdict.CONFIRMED;
    } else if (score >= suspiciousAt) {
      verdict = Verdict.SUSPICIOUS;
    } else {
      verdict = Verdict.FALSE_POSITIVE;
    }
    String rationale = reasons.isEmpty() ? "no signal fired" : String.join("; ", reasons);
    return new Decision(
        subject.getId(), verdict, score, verdict != Verdict.FALSE_POSITIVE, rationale, null, name);
  }
}
