package com.github.cc11001100.weavergirl.api.ai.decision;

/**
 * An engine that judges a {@link Subject}.
 *
 * <p>Two kinds ship in the AI base: a deterministic {@link SignalRuleEngine} (feature-supplied
 * score rules — the JEV-style discriminator made auditable) and an LLM-backed engine a feature
 * builds from the shared {@link com.github.cc11001100.weavergirl.api.ai.llm.LlmClient}. A future
 * feature can add its own engine; {@link DecisionPipeline} tries engines in order and falls back,
 * so a judgement is always produced.
 *
 * <p>An engine may be slow (a model call). Its {@link #available()} is asked before every
 * evaluation, so an engine whose credentials changed can stop being used without a restart.
 *
 * @since 1.2.0
 */
public interface DecisionEngine {

  /**
   * A stable name recorded on every {@link Decision} this engine produces, for audit and logs.
   *
   * @return the engine name, never null
   */
  String name();

  /**
   * Whether this engine can run right now. An LLM engine with no configured key is not available;
   * a deterministic engine is always available.
   *
   * @return true when {@link #evaluate} can be attempted
   */
  boolean available();

  /**
   * Judges a subject.
   *
   * <p>May be slow when it calls a model, so a caller on the application's request path should run
   * it on a worker thread. A failure is a {@link DecisionException}, not another checked exception,
   * so {@link DecisionPipeline} can fall through to the next engine.
   *
   * <p>Returning {@code null} means "I cannot judge this subject" (the subject is outside this
   * engine's domain, or no signal fired); {@link DecisionPipeline} then tries the next engine.
   * A plugin-contributed rule engine uses this to defer subjects it does not recognise to the
   * model or the deterministic floor behind it.
   *
   * @param subject the subject to judge
   * @return the judgement, or null when this engine cannot decide the subject
   * @throws DecisionException when the engine cannot produce a verdict
   */
  Decision evaluate(Subject subject) throws DecisionException;
}
