package com.github.cc11001100.weavergirl.api.ai.decision;

import com.github.cc11001100.weavergirl.api.ai.json.Json;
import com.github.cc11001100.weavergirl.api.ai.json.JsonException;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmClient;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmException;
import java.util.Map;

/**
 * A decision engine backed by a language model through the shared {@link LlmClient}.
 *
 * <p>It asks the model to judge a {@link Subject} and return a small JSON object, then parses it
 * into a {@link Decision}. It is generic: the system prompt and the reply contract are supplied by
 * the feature — a triage feature passes "you are a security engineer judging an IAST finding", a
 * hook feature passes "you choose whether a pointcut is worth hooking". Only the subject's
 * description, category, payload and signals go to the model.
 *
 * <p>Any failure (unconfigured, timeout, non-2xx, unparseable reply) becomes a {@link
 * DecisionException}, so {@link DecisionPipeline} falls back to the deterministic engine.
 *
 * <p>The payload is truncated before it is sent, so an application value cannot make the request
 * unbounded. The model's answer is treated as data: it selects a verdict and fills text fields,
 * it never supplies code.
 *
 * @since 1.2.0
 */
public final class LlmDecisionEngine implements DecisionEngine {

  /** The longest payload sent to the model; anything longer is cut with an ellipsis. */
  public static final int MAX_PAYLOAD_CHARS = 512;

  /**
   * The longest description, signal value, category or id sent to the model. The payload was the
   * only bounded field, so a subject with a huge description or signal value (a rendered stack
   * trace, a serialized object) could still make one request arbitrarily large.
   */
  public static final int MAX_FIELD_CHARS = 512;

  /** The longest whole prompt; a subject whose fields are all just under the cap is cut here. */
  public static final int MAX_PROMPT_CHARS = 4096;

  private final LlmClient client;
  private final String systemPrompt;
  private final String engineName;

  /**
   * Creates an engine over a client.
   *
   * @param client the configured client, or null for an unavailable engine
   * @param systemPrompt the feature's role and reply contract
   */
  public LlmDecisionEngine(LlmClient client, String systemPrompt) {
    this(client, systemPrompt, null);
  }

  /**
   * Creates an engine over a client with an explicit name.
   *
   * @param client the configured client, or null for an unavailable engine
   * @param systemPrompt the feature's role and reply contract
   * @param engineName the name to record on decisions, or null to derive it from the model
   */
  public LlmDecisionEngine(LlmClient client, String systemPrompt, String engineName) {
    this.client = client;
    this.systemPrompt = systemPrompt;
    this.engineName =
        engineName == null || engineName.trim().isEmpty()
            ? "llm:" + (client == null || client.model().isEmpty() ? "?" : client.model())
            : engineName.trim();
  }

  @Override
  public String name() {
    return engineName;
  }

  @Override
  public boolean available() {
    return client != null && client.isAvailable();
  }

  @Override
  public Decision evaluate(Subject subject) throws DecisionException {
    if (!available()) {
      throw new DecisionException("the model is not configured");
    }
    if (subject == null) {
      throw new DecisionException("no subject to judge");
    }
    try {
      String content = client.chat(systemPrompt, buildPrompt(subject));
      return parse(subject, content);
    } catch (LlmException failure) {
      throw new DecisionException("model judgement failed: " + failure.getMessage(), failure);
    }
  }

  /**
   * Builds the user prompt for one subject: its identity, description, a bounded payload and its
   * signals.
   *
   * @param subject the subject to describe
   * @return the user prompt
   */
  public static String buildPrompt(Subject subject) {
    StringBuilder prompt = new StringBuilder(256);
    prompt.append("Subject: ").append(cut(subject.getId(), MAX_FIELD_CHARS)).append('\n');
    if (subject.getCategory() != null) {
      prompt.append("Category: ").append(cut(subject.getCategory(), MAX_FIELD_CHARS)).append('\n');
    }
    if (subject.getDescription() != null) {
      prompt.append("Description: ")
          .append(cut(subject.getDescription(), MAX_FIELD_CHARS))
          .append('\n');
    }
    if (subject.getPayload() != null) {
      prompt.append("Value: ").append(cut(subject.getPayload(), MAX_PAYLOAD_CHARS)).append('\n');
    }
    if (!subject.getSignals().isEmpty() && prompt.length() < MAX_PROMPT_CHARS) {
      prompt.append("Signals:\n");
      for (Map.Entry<String, Object> entry : subject.getSignals().entrySet()) {
        // Stop adding signals rather than letting the tail of the map push the prompt past the
        // cap: a subject with many signals would otherwise still exceed it.
        if (prompt.length() >= MAX_PROMPT_CHARS) {
          prompt.append("  (more signals omitted)\n");
          break;
        }
        prompt
            .append("  ")
            .append(cut(entry.getKey(), MAX_FIELD_CHARS))
            .append('=')
            .append(cut(String.valueOf(entry.getValue()), MAX_FIELD_CHARS))
            .append('\n');
      }
    }
    return prompt.toString();
  }

  /** {@code text} unchanged when short enough, otherwise cut with an ellipsis. */
  private static String cut(String text, int limit) {
    if (text == null) {
      return "";
    }
    return text.length() > limit ? text.substring(0, limit) + "..." : text;
  }

  /**
   * Parses the model's JSON answer into a decision.
   *
   * <p>{@code verdict} is one of the three names, case-insensitively; anything else is treated as
   * {@link Verdict#SUSPICIOUS} rather than trusted. {@code confidence} is clamped to [0,1],
   * {@code actionable} may also be spelled {@code exploitable}.
   *
   * @param subject the subject that was judged
   * @param content the model's reply
   * @return the decision
   * @throws DecisionException when the reply is not a JSON object
   */
  Decision parse(Subject subject, String content) throws DecisionException {
    Map<String, Object> fields;
    try {
      fields = Json.parseObjectLoose(content);
    } catch (JsonException badReply) {
      throw new DecisionException("model reply was not JSON: " + badReply.getMessage(), badReply);
    }
    Verdict verdict;
    String verdictText = Json.string(fields, "verdict");
    try {
      verdict =
          verdictText == null
              ? Verdict.SUSPICIOUS
              : Verdict.valueOf(verdictText.trim().toUpperCase(java.util.Locale.ROOT));
    } catch (IllegalArgumentException unknownVerdict) {
      verdict = Verdict.SUSPICIOUS;
    }
    double confidence = Json.number(fields, "confidence", 0.5);
    boolean actionable =
        Json.bool(fields, "actionable", false) || Json.bool(fields, "exploitable", false);
    return new Decision(
        subject.getId(),
        verdict,
        confidence,
        actionable,
        Json.string(fields, "rationale"),
        Json.string(fields, "remediation"),
        engineName);
  }
}
