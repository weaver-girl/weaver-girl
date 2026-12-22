package com.github.cc11001100.weavergirl.runtime.ai;

import com.github.cc11001100.weavergirl.api.ai.decision.DecisionPipeline;
import com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmConfig;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmClient;
import com.github.cc11001100.weavergirl.api.ai.llm.OpenAiCompatibleLlmClient;

/**
 * The configuration of the AI capability, read once at plugin start.
 *
 * <p>Two halves come out of one config block, which is the point of the split: {@link #llm()} is
 * the transport every LLM-backed feature shares, and {@link #pipeline()} is the JEV-style
 * decision model (the model first, a deterministic floor last) that judges without a caller
 * having to know which engine answered. A deployment that configures only
 * {@code aiEnabled/aiEndpoint/aiApiKey/aiModel/aiTimeoutMs} gets both.
 *
 * <p>All keys are read through {@link com.github.cc11001100.weavergirl.api.plugin.PluginContext},
 * so a plugin section ({@code plugins.ai-control.aiEndpoint}), a namespaced system property and a
 * top-level key all work.
 */
final class AiCapabilityConfig {

  /** Whether the AI capability is switched on and has an endpoint. */
  static final String KEY_ENABLED = "aiEnabled";

  /** A second switch that turns on only the decision model, without any model credentials. */
  static final String KEY_DECISION_ENABLED = "aiDecisionEnabled";

  private static final String MSG_RULE_SIGNAL_TAINT = "taint.sink";
  private static final String MSG_RULE_SIGNAL_EXPLOIT = "reachableFromSource";

  private final LlmConfig llm;
  private final int retries;
  private final long backoffMs;

  private AiCapabilityConfig(LlmConfig llm, int retries, long backoffMs) {
    this.llm = llm;
    this.retries = retries;
    this.backoffMs = backoffMs;
  }

  /**
   * Reads the configuration.
   *
   * @param context the plugin context
   * @return the configuration; its {@link #llm()} is unconfigured when no endpoint was set
   */
  static AiCapabilityConfig read(com.github.cc11001100.weavergirl.api.plugin.PluginContext context) {
    String endpoint = context.getConfig("aiEndpoint");
    String apiKey = context.getConfig("aiApiKey");
    String model = context.getConfig("aiModel");
    int timeoutMs = context.getConfigInt("aiTimeoutMs", LlmConfig.DEFAULT_TIMEOUT_MS);
    int retries = context.getConfigInt("aiMaxAttempts", LlmConfig.DEFAULT_MAX_ATTEMPTS);
    long backoffMs = context.getConfigInt("aiRetryBackoffMs", 200);
    boolean requireKey = context.getConfigBoolean("aiRequireApiKey", false);
    LlmConfig config =
        new LlmConfig(endpoint, apiKey, model, timeoutMs, retries, backoffMs, requireKey);
    return new AiCapabilityConfig(config, retries, backoffMs);
  }

  /**
   * Whether the capability is enabled: the master switch with an endpoint, or the decision-only
   * switch (which needs no credentials, because the deterministic floor decides).
   */
  static boolean isEnabled(com.github.cc11001100.weavergirl.api.plugin.PluginContext context) {
    boolean master = context.getConfigBoolean(KEY_ENABLED, false) && context.getConfig("aiEndpoint") != null;
    boolean decisionOnly = context.getConfigBoolean(KEY_DECISION_ENABLED, false);
    return master || decisionOnly;
  }

  /**
   * Whether the configured endpoint is a well formed {@code http}/{@code https} URL.
   *
   * <p>{@code aiEnabled} plus a typo'd endpoint ("api.openai.com/v1/chat/completions" with no
   * scheme) still reads as "enabled", and the failure only appears at the first call. The plugin
   * logs a warning at start when this is false, so an operator sees it before sending an
   * instruction.
   *
   * @param context the plugin context
   * @return true when an endpoint is set and parses as an http(s) URL
   */
  static boolean hasUsableEndpoint(com.github.cc11001100.weavergirl.api.plugin.PluginContext context) {
    LlmConfig candidate =
        new LlmConfig(
            context.getConfig("aiEndpoint"), null, context.getConfig("aiModel"), 0);
    return candidate.hasUsableEndpoint();
  }

  /**
   * Reads the rate cap and breaker keys into a limiter, or null when none is configured.
   *
   * <p>{@code aiRateLimit} is calls per {@code aiRateWindowMs} (default 1000); a non-positive value
   * is unlimited. {@code aiBreakerFailures} / {@code aiBreakerCooldownMs} control the breaker; a
   * non-positive failure count leaves it closed. {@code aiTokenBudget} caps tokens per window; a
   * non-positive value lifts the budget.
   *
   * @param context the plugin context
   * @return the limiter, or null
   */
  static com.github.cc11001100.weavergirl.api.ai.llm.LlmRateLimiter rateLimiter(
      com.github.cc11001100.weavergirl.api.plugin.PluginContext context) {
    int permits = context.getConfigInt("aiRateLimit", 0);
    int failures = context.getConfigInt("aiBreakerFailures", 0);
    // Read as a long: a budget above Integer.MAX_VALUE used to overflow to a negative value,
    // which the constructor reads as "no budget" and silently lifts the cap it was meant to set.
    long tokens = context.getConfigLong("aiTokenBudget", 0L);
    if (permits <= 0 && failures <= 0 && tokens <= 0) {
      return null;
    }
    long windowMs = context.getConfigInt("aiRateWindowMs", 1000);
    long cooldownMs = context.getConfigInt("aiBreakerCooldownMs", 60_000);
    return new com.github.cc11001100.weavergirl.api.ai.llm.LlmRateLimiter(
        permits, windowMs, failures, cooldownMs, tokens);
  }

  /**
   * Reads {@code aiRuleSet}, a declarative rule pack, or null when none is configured.
   *
   * <p>The pack is a JSON document (see {@code RuleSet}); a malformed one is refused here, at
   * start, rather than failing every judgement later.
   *
   * @param context the plugin context
   * @return the parsed rule set, or null
   * @throws IllegalArgumentException when the pack is malformed
   */
  static com.github.cc11001100.weavergirl.api.ai.decision.RuleSet ruleSet(
      com.github.cc11001100.weavergirl.api.plugin.PluginContext context) {
    String document = context.getConfig("aiRuleSet");
    if (document == null || document.trim().isEmpty()) {
      return null;
    }
    return com.github.cc11001100.weavergirl.api.ai.decision.RuleSet.parse(document);
  }

  /** The shared model client. */
  LlmClient llm() {
    return new OpenAiCompatibleLlmClient(llm);
  }

  /**
   * The shared model client behind a limiter, or without one when {@code limiter} is null.
   *
   * @param limiter the cap, or null
   * @return the client
   */
  LlmClient llm(com.github.cc11001100.weavergirl.api.ai.llm.LlmRateLimiter limiter) {
    return new OpenAiCompatibleLlmClient(llm, limiter);
  }

  /** The shared configuration, for logs that must not print the key. */
  LlmConfig llmConfig() {
    return llm;
  }

  /** The total attempts for a retryable model failure. */
  int retries() {
    return retries;
  }

  /** The first backoff step for a retryable model failure. */
  long backoffMs() {
    return backoffMs;
  }

  /**
   * Builds the default decision pipeline: the model first when a client is available, then a
   * deterministic floor that scores two feature-neutral signals every product's subject can carry
   * ({@code taint.sink}, {@code reachableFromSource}). The floor is what makes the pipeline always
   * decide, which is the guarantee a caller relies on.
   *
   * <p>The floor's rules are deliberately generic: a product's own knowledge belongs in its own
   * engine, contributed through {@code PluginContext.registerAiSignalRules}, which runs ahead of
   * this one.
   *
   * @param client the shared client, or null when only the deterministic half is enabled
   * @return the pipeline
   */
  DecisionPipeline pipeline(LlmClient client) {
    return pipeline(client, null);
  }

  /**
   * Builds the default decision pipeline, with a configured rule pack as the deterministic floor
   * when one is given.
   *
   * <p>A rule pack replaces the two-signal generic floor: a deployment that configured
   * {@code aiRuleSet} knows its own domain better than the generic floor does.
   *
   * @param client the shared client, or null when only the deterministic half is enabled
   * @param configuredFloor the rule pack's engine, or null for the generic floor
   * @return the pipeline
   */
  DecisionPipeline pipeline(
      LlmClient client, SignalRuleEngine configuredFloor) {
    java.util.List<SignalRuleEngine.SignalRule> floorRules =
        java.util.Arrays.<SignalRuleEngine.SignalRule>asList(
            new SignalRuleEngine.SignalRule() {
              @Override
              public double weight(com.github.cc11001100.weavergirl.api.ai.decision.Subject subject) {
                return Boolean.TRUE.equals(subject.getSignals().get(MSG_RULE_SIGNAL_TAINT))
                    ? 0.4
                    : 0.0;
              }

              @Override
              public String reason(
                  com.github.cc11001100.weavergirl.api.ai.decision.Subject subject) {
                return "the value reaches a taint sink";
              }
            },
            new SignalRuleEngine.SignalRule() {
              @Override
              public double weight(com.github.cc11001100.weavergirl.api.ai.decision.Subject subject) {
                return Boolean.TRUE.equals(subject.getSignals().get(MSG_RULE_SIGNAL_EXPLOIT))
                    ? 0.3
                    : 0.0;
              }

              @Override
              public String reason(
                  com.github.cc11001100.weavergirl.api.ai.decision.Subject subject) {
                return "the sink is reachable from an entry point";
              }
            });
    SignalRuleEngine floor =
        configuredFloor != null
            ? configuredFloor
            : new SignalRuleEngine("ai-floor-rules", 0.0, 0.7, 0.4, floorRules);
    if (client == null) {
      return new DecisionPipeline(floor);
    }
    return new DecisionPipeline(
        new com.github.cc11001100.weavergirl.api.ai.decision.LlmDecisionEngine(
            client, GENERIC_JUDGE_PROMPT),
        floor);
  }

  /**
   * The default judge prompt: feature-neutral, so the same pipeline can answer a triage question,
   * a hook question and a span question. A model that answers outside the contract is treated as
   * {@code SUSPICIOUS}, never trusted.
   */
  static final String GENERIC_JUDGE_PROMPT =
      "You judge one subject for a Java instrumentation agent. Answer ONLY a single JSON object "
          + "with these fields: {\"verdict\":\"CONFIRMED\"|\"SUSPICIOUS\"|\"FALSE_POSITIVE\", "
          + "\"confidence\":0.0-1.0, \"actionable\":true|false, \"rationale\":\"one sentence\", "
          + "\"remediation\":\"one sentence or empty\"}. CONFIRMED means the subject is a real "
          + "problem worth acting on; SUSPICIOUS means plausible but unproven; FALSE_POSITIVE "
          + "means the input does not lead to the dangerous outcome. Do not answer anything else.";
}
