package com.github.cc11001100.weavergirl.runtime.ai;

import com.github.cc11001100.weavergirl.api.ai.AiControlService;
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
    return context.getConfigBoolean("aiEnabled", false)
        && context.getConfig("aiEndpoint") != null;
  }

  @Override
  public void init(PluginContext context) {
    // init() runs before isEnabled(). Building a client for an unconfigured capability would leave
    // a service that every management call has to reject.
    if (!isEnabled(context)) {
      return;
    }
    String endpoint = context.getConfig("aiEndpoint");
    String apiKey = context.getConfig("aiApiKey");
    String model = context.getConfig("aiModel");
    int timeoutMs = context.getConfigInt("aiTimeoutMs", OpenAiCompatibleClient.DEFAULT_TIMEOUT_MS);
    AiControlService impl = new AiControlServiceImpl(endpoint, apiKey, model, timeoutMs);
    service = impl;
    PluginServices.register(AiControlService.class, impl);
    // Report only that a key is present, never its value or length beyond a presence flag.
    log.info(
        "AI control enabled: model={} endpointHost={} credential={}",
        model == null ? "(default)" : model,
        hostOf(endpoint),
        apiKey == null || apiKey.isEmpty() ? "none" : "set");
  }

  @Override
  public void registerInterceptors(InterceptorRegistry registry) {
    // No static interceptors; the AI registers hooks at runtime through the registry.
  }

  @Override
  public void destroy() {
    if (service != null) {
      PluginServices.unregister(service);
      service = null;
    }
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
