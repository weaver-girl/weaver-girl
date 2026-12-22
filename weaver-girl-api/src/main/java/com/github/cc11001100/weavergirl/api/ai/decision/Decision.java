package com.github.cc11001100.weavergirl.api.ai.decision;

/**
 * The judgement one engine returned for one subject.
 *
 * <p>Field names are feature-neutral on purpose: the same shape records "this hook is worth
 * adding", "this finding is exploitable" and "this slow call should be sampled", so a consumer
 * (the management API, an alert channel, a span processor) renders one record type wherever the
 * judgement came from. {@link #getEngine()} records which engine answered, so a deterministic
 * verdict and a model verdict are never confused in an audit trail.
 *
 * <p>Immutable.
 *
 * @since 1.2.0
 */
public final class Decision {

  private final String subjectId;
  private final Verdict verdict;
  private final double confidence;
  private final boolean actionable;
  private final String rationale;
  private final String remediation;
  private final String engine;

  /**
   * Creates a decision.
   *
   * @param subjectId the subject this judges, for correlation
   * @param verdict the conclusion; null is treated as {@link Verdict#SUSPICIOUS}
   * @param confidence how sure the engine is, clamped to [0,1]
   * @param actionable whether the consumer should act (report, register, block)
   * @param rationale why the engine concluded this, for an audit trail; may be null
   * @param remediation what to do about it, or null when nothing applies
   * @param engine the engine's stable name
   */
  public Decision(
      String subjectId,
      Verdict verdict,
      double confidence,
      boolean actionable,
      String rationale,
      String remediation,
      String engine) {
    this.subjectId = subjectId;
    this.verdict = verdict == null ? Verdict.SUSPICIOUS : verdict;
    this.confidence = clamp(confidence);
    this.actionable = actionable;
    this.rationale = rationale;
    this.remediation = remediation;
    this.engine = engine;
  }

  /** @return the subject this judges */
  public String getSubjectId() {
    return subjectId;
  }

  /** @return the conclusion; never null */
  public Verdict getVerdict() {
    return verdict;
  }

  /** @return confidence in the verdict, in [0,1] */
  public double getConfidence() {
    return confidence;
  }

  /** @return whether the consumer should act on this verdict */
  public boolean isActionable() {
    return actionable;
  }

  /** @return why the engine concluded this, or null */
  public String getRationale() {
    return rationale;
  }

  /** @return what to do about it, or null */
  public String getRemediation() {
    return remediation;
  }

  /** @return the engine's stable name; never null */
  public String getEngine() {
    return engine;
  }

  /**
   * A one-line render for logs and management responses.
   *
   * @return the verdict, confidence, engine and rationale
   */
  @Override
  public String toString() {
    return "Decision{subject="
        + subjectId
        + ", verdict="
        + verdict
        + ", confidence="
        + confidence
        + ", actionable="
        + actionable
        + ", engine="
        + engine
        + ", rationale="
        + rationale
        + "}";
  }

  private static double clamp(double value) {
    if (value < 0.0) {
      return 0.0;
    }
    if (value > 1.0) {
      return 1.0;
    }
    return value;
  }
}
