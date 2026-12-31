package com.github.cc11001100.weavergirl.api.ai;

import com.github.cc11001100.weavergirl.api.ai.decision.Decision;
import com.github.cc11001100.weavergirl.api.ai.decision.DecisionException;
import com.github.cc11001100.weavergirl.api.ai.decision.Subject;
import com.github.cc11001100.weavergirl.api.ai.decision.Verdict;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The convenience surface over {@link AiServices}: one decision reduces to one verdict, one
 * boolean, one line, and one structured event, without a caller spelling out a {@link Subject}
 * builder and a callback class.
 *
 * <p>This is what an interceptor, a span processor, a sampling strategy or an alert channel should
 * call when it wants an AI judgement inline. It is deliberately closer to a Java API than to a
 * model API: a caller asks "is this worth acting on", "how sure is it", "what does the model think
 * the fix is", and gets a plain value. The model is never called on the caller's thread — every
 * helper here that reaches a pipeline runs off-thread on the facade's bounded pool, so a hook on
 * the request path pays one queue offer, not a round trip.
 *
 * <p>Every helper degrades rather than throws: with nothing installed {@link #isAvailable()} is
 * false, {@link #judge} answers null, {@link #isConfirmed} answers false, and
 * {@link #evaluateAsync} reports a failure. An AI that is off is indistinguishable from an AI that
 * said nothing, which is exactly what a feature wants.
 *
 * @since 1.2.0
 */
public final class AiSupport {

  /** How much of a subject's payload a helper sends to the model by default. */
  public static final int DEFAULT_PAYLOAD_LIMIT = 512;

  /**
   * The event type of a judgement published on the public event bus, so a product can build an
   * audit trail (or a chatOps digest) by listening for it instead of holding a callback.
   */
  public static final String DECISION_EVENT_TYPE = "ai-decision";

  private AiSupport() {}

  // ===== Availability and the model =====

  /**
   * Whether a model is configured. A deterministic-only installation answers false here; use
   * {@link #canDecide} for "some pipeline can judge".
   *
   * @return true when a model can be called
   */
  public static boolean isAvailable() {
    return AiServices.isAvailable();
  }

  /**
   * Whether any judgement can be produced right now — a model, a contributed deterministic engine,
   * or the installed floor.
   *
   * @return true when {@link #judge} could answer
   */
  public static boolean canDecide() {
    return AiServices.canDecide();
  }

  /**
   * The configured model name, for an audit line. Never carries credentials.
   *
   * @return the model name, or an empty string when no model is configured
   */
  public static String model() {
    return AiServices.modelName();
  }

  /**
   * Sends one model call and returns the reply text.
   *
   * <p><b>Blocks.</b> This is the raw transport, for a feature that builds its own prompt and parses
   * its own answer. On the application's request path use {@link #askAsync} instead; a synchronous
   * call is appropriate on a management endpoint, a startup path, or a worker thread of the caller's
   * own.
   *
   * @param system the role and the output contract
   * @param user the specific request
   * @return the reply text
   * @throws LlmException when no model is configured or the call fails
   */
  public static String ask(String system, String user) throws LlmException {
    return AiServices.chat(system, user);
  }

  /**
   * Sends one model call attributed to the caller, so the model-call ledger can say who spends the
   * quota. Blocks exactly like {@link #ask}.
   *
   * @param requester the feature that asked, or null
   * @param system the role and the output contract
   * @param user the specific request
   * @return the reply text
   * @throws LlmException when no model is configured or the call fails
   */
  public static String askAs(String requester, String system, String user) throws LlmException {
    return AiServices.chatAs(requester, system, user);
  }

  /**
   * Sends one model call off the caller's thread and hands the reply to {@code callback}. Never
   * blocks; a failed or dropped call reports {@link LlmCallback#onFailure}.
   *
   * @param system the role and the output contract
   * @param user the specific request
   * @param callback the receiver
   */
  public static void askAsync(String system, String user, final LlmCallback callback) {
    askAsync(null, system, user, callback);
  }

  /**
   * Sends one model call off the caller's thread, attributed to the feature that asked.
   *
   * @param requester the feature that asked, or null
   * @param system the role and the output contract
   * @param user the specific request
   * @param callback the receiver
   */
  public static void askAsync(
      String requester, String system, String user, final LlmCallback callback) {
    if (callback == null) {
      return;
    }
    AiServices.chatAsync(
        requester,
        system,
        user,
        new AiServices.ChatCallback() {
          @Override
          public void onReply(String reply) {
            callback.onReply(reply);
          }

          @Override
          public void onFailure(String error) {
            callback.onFailure(error);
          }
        });
  }

  /** Receives the outcome of an asynchronous model call. */
  public interface LlmCallback {

    /**
     * Called with the reply text.
     *
     * @param reply the assistant message's content, never null
     */
    void onReply(String reply);

    /**
     * Called when no reply could be produced.
     *
     * @param error why there is no reply, never null
     */
    void onFailure(String error);
  }

  // ===== Judgement, the JEV half =====

  /**
   * Judges a subject with the default pipeline, answering null when it cannot decide.
   *
   * <p><b>May block</b> when a model is the first engine. Prefer
   * {@link #evaluateAsync(Subject, AiServices.DecisionCallback)} on a request path.
   *
   * @param subject the subject, or null
   * @return the judgement, or null
   */
  public static Decision judge(Subject subject) {
    return AiServices.evaluateOrNull(subject);
  }

  /**
   * Judges a subject with the named pipeline, answering null instead of throwing.
   *
   * @param pipelineName the registered pipeline name
   * @param subject the subject
   * @return the judgement, or null when the pipeline is missing or cannot decide
   */
  public static Decision judge(String pipelineName, Subject subject) {
    return AiServices.evaluateOrNull(pipelineName, subject);
  }

  /**
   * Judges a subject with a rule set, with no model in the loop.
   *
   * <p>This is the JEV half a deployment configures as data: a rule pack parsed once and evaluated
   * for every subject, deterministic and reproducible. A subject outside the rule set's domain
   * answers null when the set was configured with {@code deferWhenNoSignal}, so a caller can fall
   * back to a model or a broader floor.
   *
   * @param ruleSet the rule set, or null
   * @param subject the subject
   * @return the judgement, or null
   */
  public static Decision judge(
      com.github.cc11001100.weavergirl.api.ai.decision.RuleSet ruleSet, Subject subject) {
    return judge(null, ruleSet, subject);
  }

  /**
   * Judges a subject with a rule set and records the judgement (or the skip) on the audit ring.
   *
   * @param requester the feature that asked, or null
   * @param ruleSet the rule set, or null
   * @param subject the subject, or null
   * @return the judgement, or null
   */
  public static Decision judge(
      String requester,
      com.github.cc11001100.weavergirl.api.ai.decision.RuleSet ruleSet,
      Subject subject) {
    if (ruleSet == null || subject == null) {
      return null;
    }
    Decision decision = null;
    try {
      // SignalRuleEngine.evaluate is unchecked; the catch keeps a future engine that throws
      // DecisionException from escaping, without declaring it here.
      decision = ruleSet.engine().evaluate(subject);
    } catch (RuntimeException ruleBug) {
      decision = null;
    }
    AiServices.audit(requester, ruleSet.name(), subject, decision);
    return decision;
  }

  /**
   * Judges a subject with the default pipeline and records the requesting feature on the audit
   * ring, so a later management query can say who asked for this verdict.
   *
   * @param requester the feature that asked, or null
   * @param subject the subject
   * @return the judgement, or null
   */
  public static Decision judgeAs(String requester, Subject subject) {
    return AiServices.evaluateOrNullAs(requester, subject);
  }

  /**
   * Parses a rule pack, or answers null for a document that is not a rule set.
   *
   * <p>This is the shape a configuration source uses: a malformed pack is refused at load time and
   * reported, rather than failing every judgement later.
   *
   * @param json the rule set JSON document
   * @return the parsed set, or null when the document is invalid
   */
  public static com.github.cc11001100.weavergirl.api.ai.decision.RuleSet parseRuleSet(String json) {
    try {
      return com.github.cc11001100.weavergirl.api.ai.decision.RuleSet.parse(json);
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  /**
   * Judges a subject off the caller's thread and reports the outcome.
   *
   * @param subject the subject, or null
   * @param callback the receiver, or null to ignore the outcome
   */
  public static void evaluateAsync(Subject subject, AiServices.DecisionCallback callback) {
    AiServices.evaluateAsync(subject, callback);
  }

  /**
   * One boolean answer: is this subject confirmed?
   *
   * <p>Synchronously judges the subject and answers false for anything short of
   * {@link Verdict#CONFIRMED} — including "no pipeline", "the model failed", and
   * {@link Verdict#SUSPICIOUS}. A caller that must not block on a model uses
   * {@link #judgeAsync} and applies its own threshold in the callback.
   *
   * @param subject the subject
   * @return true only when at least one engine answered CONFIRMED
   */
  public static boolean isConfirmed(Subject subject) {
    return verdictOf(subject) == Verdict.CONFIRMED;
  }

  /**
   * One verdict answer, or null when nothing could judge the subject.
   *
   * @param subject the subject
   * @return the verdict, or null
   */
  public static Verdict verdictOf(Subject subject) {
    Decision decision = AiServices.evaluateOrNull(subject);
    return decision == null ? null : decision.getVerdict();
  }

  /**
   * Judges off-thread and answers one boolean, with the same "only CONFIRMED is true" rule as
   * {@link #isConfirmed}.
   *
   * @param subject the subject
   * @param callback the receiver, or null to ignore the outcome
   */
  public static void isConfirmedAsync(Subject subject, final BooleanCallback callback) {
    if (callback == null) {
      return;
    }
    AiServices.evaluateAsync(
        subject,
        new AiServices.DecisionCallback() {
          @Override
          public void onDecision(Decision decision) {
            callback.onResult(decision.getVerdict() == Verdict.CONFIRMED, decision);
          }

          @Override
          public void onFailure(String error) {
            callback.onResult(false, null);
          }
        });
  }

  /** Receives one boolean judgement and the decision behind it, or null when there was none. */
  public interface BooleanCallback {

    /**
     * Called once with the answer.
     *
     * @param answer whether the subject was confirmed
     * @param decision the full judgement, or null when nothing could judge
     */
    void onResult(boolean answer, Decision decision);
  }

  // ===== Subject helpers =====

  /**
   * Builds a subject, cutting a payload that is longer than {@link #DEFAULT_PAYLOAD_LIMIT}.
   *
   * <p>An application value can be arbitrarily long (a request body, a SQL statement, a stack
   * trace), and sending it whole would make the request unbounded and the bill unpredictable. The
   * payload is the one field that carries application data, so it is the one that is bounded.
   *
   * @param id a stable identifier, for correlation and caching
   * @param category a feature-defined class of subject
   * @param description the plain-text description a model reads
   * @param payload the value to inspect, or null
   * @return the subject
   */
  public static Subject subject(String id, String category, String description, String payload) {
    return subject(id, category, description, payload, DEFAULT_PAYLOAD_LIMIT);
  }

  /**
   * Builds a subject with an explicit payload limit.
   *
   * @param id the identifier
   * @param category the category
   * @param description the description
   * @param payload the value, or null
   * @param payloadLimit how many characters of {@code payload} to keep; a non-positive value keeps
   *     the whole payload
   * @return the subject
   */
  public static Subject subject(
      String id, String category, String description, String payload, int payloadLimit) {
    Subject.Builder builder =
        Subject.builder().id(id).category(category).description(description);
    if (payload != null) {
      if (payloadLimit > 0 && payload.length() > payloadLimit) {
        builder.payload(payload.substring(0, payloadLimit) + "...");
      } else {
        builder.payload(payload);
      }
    }
    return builder.build();
  }

  // ===== Publishing a judgement =====

  /**
   * Publishes a judgement on the public event bus as a single {@code ai-decision} event.
   *
   * <p>A feature that judges off-thread usually only wants the audit trail and the chatOps digest;
   * this turns one {@link Decision} into one {@code InterceptorEvent} (verdict, confidence,
   * actionable, engine, rationale and remediation as attributes) with no listener to write.
   *
   * @param plugin the feature that asked for the judgement, for the event's {@code plugin} field
   * @param subjectId the subject the judgement is about
   * @param decision the judgement, or null (a null judgement publishes nothing)
   */
  public static void publishDecision(String plugin, String subjectId, Decision decision) {
    if (decision == null) {
      return;
    }
    com.github.cc11001100.weavergirl.api.event.InterceptorEvent.Builder event =
        com.github.cc11001100.weavergirl.api.event.InterceptorEvent.builder()
            .type(DECISION_EVENT_TYPE)
            .plugin(plugin)
            .className(subjectId)
            .attribute("verdict", String.valueOf(decision.getVerdict()))
            .attribute("confidence", String.valueOf(decision.getConfidence()))
            .attribute("actionable", String.valueOf(decision.isActionable()))
            .attribute("engine", String.valueOf(decision.getEngine()));
    // Carried here, not left to the publish path: an async judgement runs on the AI worker, whose
    // own thread has no span — the trace belongs to the request that asked. The caller's context is
    // propagated to the worker (AiServices.submit), but its current-span slot is what decides the
    // stamp, so copy it onto the event now.
    com.github.cc11001100.weavergirl.api.tracing.SpanContext span =
        com.github.cc11001100.weavergirl.api.tracing.Tracer.getCurrentSpan();
    if (span != null) {
      event.attribute(
          com.github.cc11001100.weavergirl.api.event.InterceptorEvent.TRACE_ID,
          span.getTraceId());
      event.attribute(
          com.github.cc11001100.weavergirl.api.event.InterceptorEvent.SPAN_ID,
          span.getSpanId());
    }
    if (decision.getRationale() != null) {
      event.attribute("rationale", decision.getRationale());
    }
    if (decision.getRemediation() != null) {
      event.attribute("remediation", decision.getRemediation());
    }
    com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher.getInstance()
        .publish(event.build());
  }

  /**
   * Judges off-thread and publishes the judgement as a {@code ai-decision} event. The one-call shape
   * for a fire-and-forget feature, such as a span processor or a sampling strategy.
   *
   * @param plugin the feature name, for the event's {@code plugin} field
   * @param subject the subject to judge
   */
  public static void judgeAndPublish(final String plugin, Subject subject) {
    if (subject == null) {
      return;
    }
    final String subjectId = subject.getId();
    AiServices.evaluateAsync(
        subject,
        new AiServices.DecisionCallback() {
          @Override
          public void onDecision(Decision decision) {
            publishDecision(plugin, subjectId, decision);
          }

          @Override
          public void onFailure(String error) {
            // Nothing judged: an audit event for a skipped judgement is noise, not a record.
          }
        });
  }

  // ===== Degradation and limits =====

  /**
   * The state of the base for a diagnostic response: whether a model and a pipeline are installed,
   * the model name, the engines and the named pipelines. Never carries credentials.
   *
   * @return the state snapshot
   */
  public static Map<String, Object> state() {
    return Collections.unmodifiableMap(new LinkedHashMap<>(AiServices.snapshot()));
  }

  /**
   * The most recent judgements, oldest first.
   *
   * @return an immutable snapshot of the audit ring
   */
  public static java.util.List<AiServices.DecisionRecord> recentDecisions() {
    return AiServices.recentDecisions();
  }

  /**
   * Whether {@code decision} is at least {@link Verdict#SUSPICIOUS} (i.e. not a false positive).
   *
   * @param decision the judgement, or null
   * @return true when the judgement asks for attention
   */
  public static boolean worthAttention(Decision decision) {
    return decision != null && decision.getVerdict() != Verdict.FALSE_POSITIVE;
  }

  /**
   * Converts a {@link DecisionException} into a one-line reason for a degraded path. Never used by
   * the helpers above, which swallow the exception; exposed for a caller that judges explicitly.
   *
   * @param failure the failure
   * @return a one-line reason
   */
  public static String reason(DecisionException failure) {
    return failure == null || failure.getMessage() == null
        ? "AI judgement failed"
        : failure.getMessage();
  }
}
