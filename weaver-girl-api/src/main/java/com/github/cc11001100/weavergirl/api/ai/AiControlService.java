package com.github.cc11001100.weavergirl.api.ai;

/**
 * A capability that turns a natural-language instruction into a Hook action and applies it.
 *
 * <p>The base does not carry an LLM itself; a runtime capability plugin
 * ({@code weaver-girl-runtime-ai}) registers an implementation of this interface into {@link
 * com.github.cc11001100.weavergirl.api.plugin.PluginServices} when it is enabled (its
 * {@code aiEnabled} switch and credentials are configured). The management API, which lives in
 * core, looks the service up by this interface and never depends on the plugin's classes — the
 * same direction the rest of the base uses for optional capabilities.
 *
 * <p><b>Safety model.</b> An implementation parses the model's answer into a small, fixed action
 * vocabulary ({@link Action}) and applies it through the base's own registry. It never loads or
 * executes code the model supplied: the model chooses <em>which</em> of the allowed actions runs
 * and with what parameters, and the base's matcher/registry validates every parameter. A model
 * that hallucinates an unknown action or an unparsable pointcut is refused, not run.
 *
 * @since 1.2.0
 */
public interface AiControlService {

  /** The actions the model is allowed to choose between. */
  enum Action {
    /** Register a Hook: build an interceptor definition from a pointcut expression and apply it. */
    ADD_HOOK,
    /** Remove a Hook previously registered under the given name. */
    REMOVE_HOOK,
    /** List the currently registered interceptor definitions. */
    LIST_HOOKS,
    /** Register a field-access observation hook (direct getfield/putfield) on a class + field. */
    ADD_FIELD_HOOK,
    /** Register a catch hook: an advice that fires when a method exits throwing a type. */
    ADD_CATCH_HOOK,
    /** Explain the current state (hook count, enabled capabilities) without changing anything. */
    STATUS
  }

  /**
   * Whether this capability is live (enabled and credentials present). The management endpoint
   * answers 503 when it is not, rather than silently doing nothing.
   *
   * @return true when a command can be handled
   */
  boolean isEnabled();

  /**
   * Handles one natural-language instruction:
   *
   * <ol>
   *   <li>ask the configured model to turn it into one {@link Action} plus parameters;
   *   <li>validate the action and its parameters against the base's matchers;
   *   <li>apply it through the registry (and retransform already-loaded classes);
   *   <li>answer a structured result.
   *
   * <p>Runs synchronously on the caller's thread (the management server's request thread). It must
   * not throw: a failure (model unreachable, model returned an unusable action, the registry
   * rejected the pointcut) is a failed {@link Result}, never an exception into the HTTP handler.
   *
   * @param instruction the natural-language instruction
   * @return the outcome; never null
   */
  Result handle(String instruction);

  /**
   * The outcome of one instruction.
   *
   * @since 1.2.0
   */
  final class Result {
    private final boolean success;
    private final String action;
    private final String summary;
    private final String detail;
    private final String generated;
    private final String error;

    private Result(
        boolean success, String action, String summary, String detail, String generated,
        String error) {
      this.success = success;
      this.action = action;
      this.summary = summary;
      this.detail = detail;
      this.generated = generated;
      this.error = error;
    }

    /**
     * A successful outcome.
     *
     * @param action the action that ran, or null when the model's answer was only informational
     * @param summary a one-line human summary
     * @param detail extra detail (the applied definition, the hook list, ...), or null
     * @param generated the raw text the model was asked to produce (an audit trail), or null
     * @return a success result
     */
    public static Result ok(String action, String summary, String detail, String generated) {
      return new Result(true, action, summary, detail, generated, null);
    }

    /**
     * A failed outcome.
     *
     * @param action the action that was attempted, or null
     * @param error why it failed
     * @return a failure result
     */
    public static Result failed(String action, String error) {
      return new Result(false, action, null, null, null, error);
    }

    /** @return whether the instruction was applied */
    public boolean isSuccess() {
      return success;
    }

    /** @return the action that ran, or null */
    public String getAction() {
      return action;
    }

    /** @return a one-line summary, or null */
    public String getSummary() {
      return summary;
    }

    /** @return extra detail, or null */
    public String getDetail() {
      return detail;
    }

    /** @return the raw model output (audit), or null */
    public String getGenerated() {
      return generated;
    }

    /** @return the failure reason, or null */
    public String getError() {
      return error;
    }
  }
}
