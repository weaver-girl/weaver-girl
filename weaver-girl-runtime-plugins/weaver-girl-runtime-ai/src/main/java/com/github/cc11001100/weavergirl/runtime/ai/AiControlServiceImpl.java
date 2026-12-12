package com.github.cc11001100.weavergirl.runtime.ai;

import com.github.cc11001100.weavergirl.api.ai.AiControlService;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The {@link AiControlService} a running agent exposes: one chat completion, one parsed action, one
 * applied change.
 *
 * <p>It holds the configured client, so {@link #isEnabled()} is a plain flag and a request never
 * re-reads credentials. A model that is unreachable, returns no recognizable action, or names a
 * pointcut the base refuses all yield a failed {@link Result}: the caller (the management endpoint)
 * turns that into an HTTP status, and the application keeps running untouched.
 *
 * @since 1.2.0
 */
public final class AiControlServiceImpl implements AiControlService {

  private static final Logger log = LoggerFactory.getLogger(AiControlServiceImpl.class);

  private final OpenAiCompatibleClient client;
  private final boolean enabled;

  /**
   * Creates the service.
   *
   * @param endpoint the chat-completions URL, or null to disable
   * @param apiKey the bearer key, or null for an endpoint that needs none (local models)
   * @param model the model name, or null for the endpoint's default
   * @param timeoutMs the request timeout in milliseconds, or 0 for the default
   */
  public AiControlServiceImpl(String endpoint, String apiKey, String model, int timeoutMs) {
    boolean configured = endpoint != null && !endpoint.trim().isEmpty();
    this.client =
        configured ? new OpenAiCompatibleClient(endpoint.trim(), apiKey, model, timeoutMs) : null;
    this.enabled = configured;
  }

  @Override
  public boolean isEnabled() {
    return enabled;
  }

  @Override
  public Result handle(String instruction) {
    if (!enabled) {
      return Result.failed(null, "AI control is not configured (no aiEndpoint)");
    }
    if (instruction == null || instruction.trim().isEmpty()) {
      return Result.failed(null, "empty instruction");
    }
    String generated;
    try {
      generated =
          client.complete(
              HookPrompt.systemPrompt(HookRuleApplier.registeredNames()), instruction);
    } catch (IOException unreachable) {
      return Result.failed(null, "model call failed: " + unreachable.getMessage());
    } catch (Throwable failure) {
      return Result.failed(null, "model call failed: " + failure.getMessage());
    }
    HookPrompt.Parsed parsed = HookPrompt.parse(generated);
    if (!parsed.isPresent()) {
      // The model answered something the vocabulary does not cover. Log the raw answer (no
      // credentials are in it), and report an actionable failure rather than guessing.
      log.info("AI produced no usable action for the instruction");
      return Result.failed(
          null, "the model did not return a recognized action; raw answer: " + abbreviate(generated));
    }
    Result result = HookRuleApplier.apply(parsed, generated);
    if (result.isSuccess()) {
      log.info("AI applied {}: {}", result.getAction(), result.getSummary());
    } else {
      log.info("AI action {} failed: {}", result.getAction(), result.getError());
    }
    return result;
  }

  private static String abbreviate(String text) {
    if (text == null) {
      return "";
    }
    return text.length() <= 240 ? text : text.substring(0, 240) + "...";
  }
}
