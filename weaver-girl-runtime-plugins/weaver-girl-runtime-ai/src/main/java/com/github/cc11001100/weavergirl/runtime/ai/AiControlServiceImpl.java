package com.github.cc11001100.weavergirl.runtime.ai;

import com.github.cc11001100.weavergirl.api.ai.AiControlService;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmClient;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmException;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmConfig;
import com.github.cc11001100.weavergirl.api.ai.llm.OpenAiCompatibleLlmClient;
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

  private final LlmClient client;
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
        configured
            ? new OpenAiCompatibleLlmClient(
                new LlmConfig(endpoint.trim(), apiKey, model, timeoutMs))
            : null;
    this.enabled = configured;
  }

  /**
   * Creates the service over the client the AI capability already installed.
   *
   * <p>This is the preferred construction: the shared client carries the process-wide limiters, the
   * retry policy and the call meter, so the hook command's calls are counted and capped with every
   * other feature's instead of behind a second client. The endpoint constructor stays for a caller
   * that drives this service without the capability installed (tests, a standalone tool).
   *
   * @param client the installed model client; must not be null
   */
  public AiControlServiceImpl(LlmClient client) {
    this.client = client;
    this.enabled = client != null && client.isAvailable();
  }

  /**
   * Meters this service's calls into the process-wide metric registry.
   *
   * <p>The command service builds its own client over the same configuration, so the shared
   * client's meter does not see its calls; this mirrors it.
   *
   * @param listener the call listener
   */
  public void addCallListener(
      com.github.cc11001100.weavergirl.api.ai.llm.OpenAiCompatibleLlmClient.CallListener listener) {
    if (client instanceof com.github.cc11001100.weavergirl.api.ai.llm.OpenAiCompatibleLlmClient) {
      ((com.github.cc11001100.weavergirl.api.ai.llm.OpenAiCompatibleLlmClient) client)
          .addCallListener(listener);
    }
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
          client.chat(
              HookPrompt.systemPrompt(HookRuleApplier.registeredNames()), instruction);
    } catch (LlmException unreachable) {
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
