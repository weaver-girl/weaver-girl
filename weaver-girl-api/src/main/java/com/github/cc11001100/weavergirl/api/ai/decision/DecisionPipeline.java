package com.github.cc11001100.weavergirl.api.ai.decision;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Runs engines in order: the first available engine that produces a decision wins; an engine that
 * throws or is unavailable is skipped and the next one is tried.
 *
 * <p>The last engine should always be deterministic (a {@link SignalRuleEngine}), so a pipeline
 * yields a judgement for every subject it is given. The conventional order is the model first for
 * a nuanced answer and the deterministic floor behind it for availability, latency and cost.
 *
 * <p>Immutable after construction; {@link #evaluate} is safe to call concurrently.
 *
 * @since 1.2.0
 */
public final class DecisionPipeline {

  private final List<DecisionEngine> engines;

  /**
   * Creates a pipeline.
   *
   * @param engines the engines, tried in order; may be null or empty
   */
  public DecisionPipeline(List<DecisionEngine> engines) {
    this.engines =
        engines == null ? Collections.<DecisionEngine>emptyList() : new ArrayList<>(engines);
  }

  /**
   * Creates a pipeline from engines given in order.
   *
   * @param engines the engines, tried in order
   */
  public DecisionPipeline(DecisionEngine... engines) {
    this(Arrays.asList(engines));
  }

  /**
   * Judges a subject with the first engine that can.
   *
   * <p>An engine that is unavailable, throws a {@link DecisionException}, throws a runtime
   * exception or returns null is skipped: one engine's bug must not lose the judgement for the
   * others. An engine bug is counted by the extension performance tracker when it has a name.
   *
   * @param subject the subject to judge
   * @return the first engine's decision, never null
   * @throws DecisionException when no engine could decide (the pipeline has no usable engine)
   */
  public Decision evaluate(Subject subject) throws DecisionException {
    if (subject == null) {
      throw new DecisionException("no subject to judge");
    }
    for (DecisionEngine engine : engines) {
      if (engine == null || !engine.available()) {
        continue;
      }
      try {
        Decision decision = engine.evaluate(subject);
        if (decision != null) {
          return decision;
        }
      } catch (DecisionException skipped) {
        // fall through to the next engine
      } catch (RuntimeException engineBug) {
        // an engine bug must not lose the judgement
      }
    }
    throw new DecisionException("no engine could decide subject " + subject.getId());
  }

  /**
   * Runs an extra engine ahead of the engines this pipeline was built with.
   *
   * <p>This is how a plugin extends the process-wide judgement without replacing it: the extra
   * engine's {@link DecisionEngine#available()} decides whether it runs, and its verdict is
   * returned first when it produces one. Extras are prepended in registration order, so the most
   * recently added runs first.
   *
   * @param extra the engine to prepend; null is ignored
   * @return a new pipeline with {@code extra} first; the receiver is unchanged
   * @since 1.2.0
   */
  public DecisionPipeline withExtraEngine(DecisionEngine extra) {
    if (extra == null) {
      return this;
    }
    List<DecisionEngine> composed = new ArrayList<>(engines.size() + 1);
    composed.add(extra);
    composed.addAll(engines);
    return new DecisionPipeline(composed);
  }

  /**
   * The engines in evaluation order.
   *
   * @return a snapshot of the engine list, in order
   */
  public List<DecisionEngine> engines() {
    return new ArrayList<>(engines);
  }
}
