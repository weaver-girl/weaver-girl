package com.github.cc11001100.weavergirl.runtime.ai;

import com.github.cc11001100.weavergirl.api.ai.AiControlService;
import com.github.cc11001100.weavergirl.api.ai.AiServices;
import com.github.cc11001100.weavergirl.api.ai.decision.DecisionPipeline;
import com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmClient;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import com.github.cc11001100.weavergirl.api.plugin.PluginServices;
import com.github.cc11001100.weavergirl.api.plugin.WeaverPlugin;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * AI-native control: turns a natural-language instruction into a Hook rule (or a management
 * operation) and applies it through the base.
 *
 * <p>Enabled when {@code aiEnabled=true} and {@code aiEndpoint} is set. Configuration:
 *
 * <ul>
 *   <li>{@code aiEnabled} — the switch; off by default, so an agent never calls out unasked.
 *   <li>{@code aiEndpoint} — the OpenAI-compatible {@code /chat/completions} URL.
 *   <li>{@code aiApiKey} — the bearer key (optional: local models need none). Never logged.
 *   <li>{@code aiModel} — the model name.
 *   <li>{@code aiTimeoutMs} — the request timeout, default 20000.
 * </ul>
 *
 * <p>On start it registers an {@link AiControlService} into {@link PluginServices}; the management
 * API (core) looks it up by the interface and serves {@code POST /ai/command}. This plugin carries
 * no HTTP code of its own — it only owns the model call and the action application.
 *
 * <p><b>No key in logs, ever.</b> The key lives only in the client's {@code Authorization} header.
 * Neither this plugin nor the client prints it; a failure reports the endpoint's host and status.
 *
 * @since 1.2.0
 */
public class AiControlPlugin implements WeaverPlugin {

  static final String NAME = "ai-control";

  private static final Logger log = LoggerFactory.getLogger(AiControlPlugin.class);

  private AiControlService service;

  @Override
  public String name() {
    return NAME;
  }

  @Override
  public boolean isEnabled(PluginContext context) {
    return AiCapabilityConfig.isEnabled(context);
  }

  @Override
  public void init(PluginContext context) {
    // init() runs before isEnabled(). Building a client for an unconfigured capability would leave
    // a service that every management call has to reject.
    if (!isEnabled(context)) {
      return;
    }
    AiCapabilityConfig config = AiCapabilityConfig.read(context);
    // The cap and the rule pack are read before the client, so a malformed pack fails at start
    // instead of producing a pipeline that cannot judge.
    com.github.cc11001100.weavergirl.api.ai.llm.LlmRateLimiter limiter =
        AiCapabilityConfig.rateLimiter(context);
    com.github.cc11001100.weavergirl.api.ai.llm.LlmRateLimits.install(limiter);
    SignalRuleEngine configuredFloor;
    try {
      com.github.cc11001100.weavergirl.api.ai.decision.RuleSet ruleSet =
          AiCapabilityConfig.ruleSet(context);
      configuredFloor = ruleSet == null ? null : ruleSet.engine();
      if (ruleSet != null) {
        log.info("AI rule pack loaded: {}", ruleSet.name());
      }
    } catch (IllegalArgumentException malformedRuleSet) {
      log.warn(
          "aiRuleSet is malformed and was ignored; the generic floor runs instead: {}",
          malformedRuleSet.getMessage());
      configuredFloor = null;
    }
    LlmClient client = config.llm(limiter);
    DecisionPipeline pipeline =
        config.pipeline(client.isAvailable() ? client : null, configuredFloor);
    // A cached default judgement: the model is the expensive half, and the same subject (the same
    // finding, slow call, hook candidate) is usually judged the same way. Only the default pipeline
    // is wrapped — a named pipeline a feature registered is that feature's policy. aiDecisionCacheMs
    // of 0 leaves it uncached.
    long cacheTtlMs = context.getConfigLong("aiDecisionCacheMs", 600_000L);
    if (cacheTtlMs > 0 && pipeline != null) {
      // Each engine is cached on its own: a decorator on the pipeline would change its engine
      // list, so wrap the engines instead and rebuild the same-ordered pipeline around them.
      java.util.List<com.github.cc11001100.weavergirl.api.ai.decision.DecisionEngine> cached =
          new java.util.ArrayList<>();
      for (com.github.cc11001100.weavergirl.api.ai.decision.DecisionEngine engine :
          pipeline.engines()) {
        cached.add(
            new com.github.cc11001100.weavergirl.api.ai.decision.CachingDecisionEngine(
                engine, 1024, cacheTtlMs));
      }
      pipeline = new DecisionPipeline(cached);
    }
    // The two bases installed for the whole process: the LLM transport every feature shares, and
    // the JEV-style decision pipeline (model first, deterministic floor last). A feature reaches
    // both through AiServices from the API module, never through this plugin's classes.
    AiServices.install(client, pipeline);
    // The async judgement carries the request's trace onto the worker; a deployment that would
    // rather skip the capture can turn it off here.
    AiServices.setContextPropagation(context.getConfigBoolean("aiPropagateContext", true));
    // Meter each call into the process-wide metric registry, so a Prometheus deployment sees the
    // model's cost and latency next to everything else without a second wiring path. The command
    // service below builds its own client over the same config; it is metered too.
    if (client instanceof com.github.cc11001100.weavergirl.api.ai.llm.OpenAiCompatibleLlmClient) {
      ((com.github.cc11001100.weavergirl.api.ai.llm.OpenAiCompatibleLlmClient) client)
          .addCallListener(new LlmCallMetrics());
    }
    if (client.isAvailable()) {
      // The hook command is the one feature that needs its own service object (the management
      // endpoint looks it up by type). It uses the installed client rather than a second one over
      // the same config, so the process-wide limiters, the retry policy, the meter and the model
      // ledger see its calls like every other feature's.
      AiControlServiceImpl impl = new AiControlServiceImpl(client);
      service = impl;
      PluginServices.register(AiControlService.class, impl);
      log.info("AI hook command is available at POST /ai/command");
    }
    // Report only that a key is present, never its value or length beyond a presence flag.
    log.info(
        "AI bases enabled: model={} endpointHost={} credential={} decisionOnly={}",
        config.llmConfig().model().isEmpty()
            ? "(default)"
            : config.llmConfig().model(),
        hostOf(config.llmConfig().endpoint()),
        client.isAvailable() ? "set" : "none",
        !client.isAvailable());
    if (client.isAvailable() && !config.llmConfig().hasUsableEndpoint()) {
      // Configured but not callable: the first instruction would only report the mistake later.
      log.warn(
          "AI is enabled but aiEndpoint is not a well formed http(s) URL; model calls will fail"
              + " until it is fixed (endpointHost={})",
          hostOf(config.llmConfig().endpoint()));
    }
  }

  @Override
  public void registerInterceptors(InterceptorRegistry registry) {
    // No static interceptors; the AI registers hooks at runtime through the registry.
  }

  /**
   * Records one metric sample per model call: latency, token usage and failures.
   *
   * <p>The names are stable ({@code ai.llm.duration.ms}, {@code ai.llm.prompt.tokens},
   * {@code ai.llm.completion.tokens}, {@code ai.llm.call.failed}), and each is a plain count so a
   * Prometheus source or the default registry renders it without special casing. A listener
   * never throws out of here; a metric registry that refuses a name is a dropped sample, not a
   * failed call.
   */
  static final class LlmCallMetrics implements com.github.cc11001100.weavergirl.api.ai.llm.OpenAiCompatibleLlmClient.CallListener {

    static final String METRIC_DURATION = "ai.llm.duration.ms";
    static final String METRIC_PROMPT_TOKENS = "ai.llm.prompt.tokens";
    static final String METRIC_COMPLETION_TOKENS = "ai.llm.completion.tokens";
    static final String METRIC_FAILED = "ai.llm.call.failed";

    @Override
    public void onCall(com.github.cc11001100.weavergirl.api.ai.llm.LlmCall call) {
      try {
        com.github.cc11001100.weavergirl.api.metrics.MetricRegistry.record(
            METRIC_DURATION, call.durationMs());
        if (call.usage().isReported()) {
          com.github.cc11001100.weavergirl.api.metrics.MetricRegistry.record(
              METRIC_PROMPT_TOKENS, call.usage().promptTokens());
          com.github.cc11001100.weavergirl.api.metrics.MetricRegistry.record(
              METRIC_COMPLETION_TOKENS, call.usage().completionTokens());
        }
        if (!call.isSuccess()) {
          com.github.cc11001100.weavergirl.api.metrics.MetricRegistry.record(METRIC_FAILED, 1);
        }
      } catch (Throwable ignored) {
        // A metric registry that rejects a name must not fail the model call.
      }
    }
  }

  @Override
  public void destroy() {
    if (service != null) {
      PluginServices.unregister(service);
      service = null;
    }
    AiServices.uninstall();
    com.github.cc11001100.weavergirl.api.ai.llm.LlmRateLimits.clear();
    com.github.cc11001100.weavergirl.api.metrics.MetricRegistry.remove(LlmCallMetrics.METRIC_DURATION);
    com.github.cc11001100.weavergirl.api.metrics.MetricRegistry.remove(
        LlmCallMetrics.METRIC_PROMPT_TOKENS);
    com.github.cc11001100.weavergirl.api.metrics.MetricRegistry.remove(
        LlmCallMetrics.METRIC_COMPLETION_TOKENS);
    com.github.cc11001100.weavergirl.api.metrics.MetricRegistry.remove(LlmCallMetrics.METRIC_FAILED);
  }

  /** The endpoint host, for a log line that never includes the path or the key. */
  private static String hostOf(String endpoint) {
    try {
      return new java.net.URL(endpoint).getHost();
    } catch (java.io.IOException malformed) {
      return "(configured)";
    }
  }
}
