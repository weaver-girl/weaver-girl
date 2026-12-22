package com.github.cc11001100.weavergirl.api.ai;

import com.github.cc11001100.weavergirl.api.ai.decision.Decision;
import com.github.cc11001100.weavergirl.api.ai.decision.DecisionEngine;
import com.github.cc11001100.weavergirl.api.ai.decision.DecisionException;
import com.github.cc11001100.weavergirl.api.ai.decision.DecisionPipeline;
import com.github.cc11001100.weavergirl.api.ai.decision.Subject;
import com.github.cc11001100.weavergirl.api.ai.llm.LlmClient;
import com.github.cc11001100.weavergirl.api.context.ContextScope;
import com.github.cc11001100.weavergirl.api.context.ContextSnapshot;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The one process-wide entry point every place in the agent uses to reach the two AI bases.
 *
 * <p>This is the "global call" the base promises: an interceptor, a span processor, an alert
 * channel, a sampling strategy or a management endpoint does not construct a model client and it
 * does not depend on the AI capability plugin — it calls a static method here. The AI capability
 * plugin ({@code weaver-girl-runtime-ai}) installs the configured {@link LlmClient} and the
 * decision pipelines through {@link #install}, and withdraws them on unload. Until that happens
 * {@link #llm()} is {@code null} and {@link #isAvailable()} is {@code false}, so a hook that calls
 * this degrades to a no-op rather than failing.
 *
 * <p>The facade is in the API module on purpose: it is parent-first, so the plugin that installs
 * the client, the engine that reads it and the woven advice all resolve the same {@code Class}.
 * It holds no credentials beyond the client's own configuration, and no method logs a key.
 *
 * <h3>Two ways to call</h3>
 *
 * <ul>
 *   <li>{@link #evaluate(Subject)} and {@link #evaluateOrNull(Subject)} — synchronous. A pipeline
 *       may call a model, so a caller on the application's request path must move it to a worker.
 *   <li>{@link #evaluateAsync(Subject, DecisionCallback)} — never blocks, queues on a small
 *       bounded daemon pool, and reports a dropped task through {@link DecisionCallback#onFailure}.
 *       This is the shape a hook, a span processor or an alert channel should use.
 * </ul>
 *
 * <p>Named pipelines ({@link #register(String, DecisionPipeline)}) let several features share the
 * base without knowing each other: triage registers {@code "alert-triage"}, hook generation
 * registers {@code "hook"}, a product registers its own. {@link #evaluate(String, Subject)} picks
 * one by name; a name that is not registered is a {@link DecisionException}, never a silent null.
 *
 * @since 1.2.0
 */
public final class AiServices {

  /**
   * Receives the outcome of an asynchronous judgement.
   *
   * <p>Exactly one of the two methods is called, once. Both run on the facade's own worker thread,
   * so an implementation must be quick and must not block.
   */
  public interface DecisionCallback {

    /**
     * Called with the judgement.
     *
     * @param decision the decision, never null
     */
    void onDecision(Decision decision);

    /**
     * Called when no judgement could be produced — no pipeline installed, the queue was full, or
     * every engine failed.
     *
     * @param error why there is no judgement, never null
     */
    void onFailure(String error);
  }

  /** How many judgements may be queued before new ones are dropped rather than delayed. */
  private static final int ASYNC_QUEUE_CAPACITY = 1024;

  /** How many judgements the audit ring keeps, so a recent decision is inspectable after the fact. */
  private static final int AUDIT_CAPACITY = 200;

  /** How many model judgements may run at once. Kept small so AI can never exhaust the host. */
  private static final int ASYNC_WORKERS = 2;

  private static final Object LOCK = new Object();

  private static volatile LlmClient llm;
  private static volatile DecisionPipeline defaultPipeline;
  /**
   * Whether an asynchronous task carries the submitting thread's context (trace span,
   * ThreadContext, taint scope, tenant) onto the worker. On by default: a judgement published from
   * the pool then carries the trace id of the request that triggered it, which is what an audit
   * trail or a chatOps digest needs to correlate a verdict. A deployment can turn it off when a
   * captured context would be more expensive than the judgement itself.
   */
  private static volatile boolean propagateContext = true;

  /**
   * The process-wide kill switch. The capability plugin installs the bases; this lets an operator
   * stop every model call and judgement at runtime without unloading the plugin (a management
   * endpoint or a config watch flips it). While off, {@link #isAvailable()}, {@link #canDecide()}
   * and every judgement answer the degraded value, and {@link #chat} refuses instead of calling.
   */
  private static volatile boolean enabled = true;

  /** Per-requester model-call counts, so an operator can answer "who calls the model, and how much". */
  private static final Map<String, ModelStat> MODEL_STATS = new ConcurrentHashMap<>();

  /** How many async tasks (judgements or model calls) were refused because the queue was full. */
  private static final java.util.concurrent.atomic.AtomicLong DROPPED =
      new java.util.concurrent.atomic.AtomicLong();
  private static final Map<String, DecisionPipeline> NAMED = new ConcurrentHashMap<>();
  private static final List<DecisionEngine> EXTRA_ENGINES = new java.util.concurrent.CopyOnWriteArrayList<>();
  /**
   * The pipeline {@link #evaluate(Subject)} runs: the plugin-contributed engines first, then the
   * installed default pipeline's engines. Rebuilt after every mutation rather than per call, so a
   * judgement pays one field read for the composition.
   */
  private static volatile DecisionPipeline effectivePipeline;
  private static volatile ThreadPoolExecutor workers;

  /**
   * The most recent judgements, newest last, bounded. A judgement is what an audit trail wants:
   * who asked, what the verdict was, which engine answered and why. The ring costs a small
   * synchronized append per judgement, which is negligible beside the judgement itself.
   */
  private static final java.util.Deque<AuditEntry> AUDIT =
      new java.util.ArrayDeque<>(AUDIT_CAPACITY);
  private static final Object AUDIT_LOCK = new Object();

  private AiServices() {}

  // ===== Installation, by the AI capability plugin =====

  /**
   * Installs the configured client and the default pipeline, and (re)uses the named pipelines that
   * were registered before installation.
   *
   * <p>Called by the AI capability plugin on start. Installing again replaces the previous
   * installation, so a reload does not require a restart. Either argument may be null: a
   * deterministic-only installation (no model) is valid, and a client without a pipeline still
   * serves {@link #llm()} for a feature that builds its own engine.
   *
   * @param client the configured client, or null when no model is configured
   * @param pipeline the default decision pipeline, or null
   */
  public static void install(LlmClient client, DecisionPipeline pipeline) {
    synchronized (LOCK) {
      llm = client;
      defaultPipeline = pipeline;
      rebuildEffectivePipeline();
    }
  }

  /**
   * Withdraws the installation. A consumer that calls after this gets the degraded behaviour of
   * {@link #isAvailable()} being false; named pipelines are dropped too, because they were built
   * over the withdrawn client.
   *
   * <p>Contributed engines ({@link #addEngine}, {@link #addSignalRules}) are <strong>kept</strong>:
   * they belong to the plugins that registered them, decide without a model, and a reload of the
   * AI capability must not silently unregister another plugin's deterministic floor. Their owner
   * withdraws them when it unloads.
   */
  public static void uninstall() {
    synchronized (LOCK) {
      llm = null;
      defaultPipeline = null;
      NAMED.clear();
      rebuildEffectivePipeline();
    }
  }

  /**
   * The process-wide switch. With it off every model call and judgement degrades instead of running,
   * which is the runtime "stop spending" lever an operator has without unloading the capability.
   *
   * @param on false to stop AI everywhere; true to allow it again
   */
  public static void setEnabled(boolean on) {
    if (enabled != on) {
      enabled = on;
    }
  }

  /**
   * Whether AI is switched on process-wide. Distinct from {@link #isAvailable()}: this is the
   * operator's switch, that is whether a model is actually configured.
   *
   * @return true when AI may run
   */
  public static boolean isEnabled() {
    return enabled;
  }

  /**
   * The installed client, or null when the AI capability is off.
   *
   * @return the client, or null
   */
  public static LlmClient llm() {
    return llm;
  }

  /**
   * Whether a model is configured. A caller that only needs deterministic judgement should use
   * {@link #evaluateOrNull} and not gate on this.
   *
   * @return true when {@link #llm()} is non-null and available
   */
  public static boolean isAvailable() {
    LlmClient client = llm;
    return enabled && client != null && client.isAvailable();
  }

  /**
   * Whether judgements may run right now: the switch is on and some engine (the model, a
   * contributed engine, the installed floor) can decide.
   *
   * @return true when {@link #evaluateOrNull} could answer
   */
  public static boolean canDecide() {
    return enabled && effectivePipeline != null;
  }

  /**
   * Turns the async context hand-off on or off. On by default; a deployment whose captured context
   * (a taint scope, an MDC map) matters less than the capture cost may turn it off.
   *
   * @param on whether an async judgement carries the submitting thread's context
   */
  public static void setContextPropagation(boolean on) {
    propagateContext = on;
  }

  /**
   * Whether async judgements carry the submitting thread's context.
   *
   * @return the current hand-off setting
   */
  public static boolean isContextPropagation() {
    return propagateContext;
  }

  /**
   * The configured model name, for an audit line. Never carries credentials.
   *
   * @return the model name, or an empty string when no model is configured
   */
  public static String modelName() {
    LlmClient client = llm;
    return client == null ? "" : client.model();
  }

  /**
   * Sends one chat completion with the installed client.
   *
   * <p>Blocks on the network; the shape for a management endpoint, a startup path, or a caller's
   * own worker. On the application's request path use {@link #chatAsync}.
   *
   * @param system the system prompt
   * @param user the user prompt
   * @return the reply text, or null when no model is configured
   * @throws com.github.cc11001100.weavergirl.api.ai.llm.LlmException when the call fails
   */
  public static String chat(String system, String user)
      throws com.github.cc11001100.weavergirl.api.ai.llm.LlmException {
    return chatAs(null, system, user);
  }

  /**
   * Sends one chat completion and attributes it to the feature that asked, so the model-call
   * ledger can answer "who spends the quota". Blocks exactly like {@link #chat(String, String)}.
   *
   * @param requester the feature that asked, or null
   * @param system the system prompt
   * @param user the user prompt
   * @return the reply text
   * @throws com.github.cc11001100.weavergirl.api.ai.llm.LlmException when the call fails
   */
  public static String chatAs(String requester, String system, String user)
      throws com.github.cc11001100.weavergirl.api.ai.llm.LlmException {
    LlmClient client = llm;
    if (!enabled || client == null || !client.isAvailable()) {
      throw new com.github.cc11001100.weavergirl.api.ai.llm.LlmException(
          enabled ? "no model is configured" : "AI is switched off");
    }
    long startedAt = System.currentTimeMillis();
    boolean success = false;
    try {
      String reply = client.chat(system, user);
      success = true;
      return reply;
    } finally {
      recordModelCall(requester, client.model(), success, System.currentTimeMillis() - startedAt);
    }
  }

  /**
   * Sends one chat completion off the caller's thread on the same bounded pool that judges
   * subjects. Never blocks and never throws; a dropped or failed call reports
   * {@link ChatCallback#onFailure}.
   *
   * @param system the system prompt
   * @param user the user prompt
   * @param callback the receiver, or null to ignore the outcome
   */
  public static void chatAsync(final String system, final String user, final ChatCallback callback) {
    chatAsync(null, system, user, callback);
  }

  /**
   * Sends one chat completion off the caller's thread, attributing it to the feature that asked.
   *
   * @param requester the feature that asked, or null
   * @param system the system prompt
   * @param user the user prompt
   * @param callback the receiver, or null to ignore the outcome
   */
  public static void chatAsync(
      final String requester,
      final String system,
      final String user,
      final ChatCallback callback) {
    if (callback == null) {
      return;
    }
    LlmClient client = llm;
    if (!enabled || client == null || !client.isAvailable()) {
      callback.onFailure(enabled ? "no model is configured" : "AI is switched off");
      return;
    }
    submit(
        callback::onFailure,
        new Runnable() {
          @Override
          public void run() {
            long startedAt = System.currentTimeMillis();
            boolean success = false;
            try {
              String reply = client.chat(system, user);
              success = true;
              callback.onReply(reply);
            } catch (com.github.cc11001100.weavergirl.api.ai.llm.LlmException failed) {
              callback.onFailure(failed.getMessage());
            } catch (RuntimeException failed) {
              callback.onFailure("the model call failed");
            } finally {
              recordModelCall(
                  requester, client.model(), success, System.currentTimeMillis() - startedAt);
            }
          }
        });
  }

  /** Receives the outcome of an asynchronous model call. Exactly one method is called, once. */
  public interface ChatCallback {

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

  /**
   * Judges a subject with a named pipeline, answering null instead of throwing.
   *
   * @param name the pipeline name
   * @param subject the subject, or null
   * @return the judgement, or null when the pipeline is missing or cannot decide
   */
  public static Decision evaluateOrNull(String name, Subject subject) {
    return evaluateOrNull(name, subject, null);
  }

  /**
   * Judges a subject with a named pipeline and records the requesting feature on the audit ring.
   *
   * @param name the pipeline name
   * @param subject the subject, or null
   * @param requester the feature that asked, or null
   * @return the judgement, or null when the pipeline is missing or cannot decide
   */
  public static Decision evaluateOrNull(String name, Subject subject, String requester) {
    if (name == null || subject == null) {
      return null;
    }
    DecisionPipeline pipeline = NAMED.get(name);
    if (pipeline == null) {
      return null;
    }
    Decision decision = null;
    try {
      decision = pipeline.evaluate(subject);
    } catch (DecisionException unavailable) {
      // a judgement that could not be produced is recorded as such
    } catch (RuntimeException engineBug) {
      // an engine bug is a skipped judgement, recorded below
    }
    audit(requester, name, subject, decision);
    return decision;
  }

  /**
   * Adds an engine a plugin owns, tried before the default pipeline's own engines.
   *
   * <p>This is how a product extends the default judgement without replacing it: the engine's
   * {@link DecisionEngine#available()} decides whether it runs at all, and its verdict is returned
   * first when it produces one. Registering the same instance twice is a no-op.
   *
   * @param engine the engine to add; null is ignored
   * @see com.github.cc11001100.weavergirl.api.plugin.PluginContext#registerAiDecisionEngine
   */
  public static void addEngine(DecisionEngine engine) {
    if (engine == null) {
      return;
    }
    synchronized (LOCK) {
      if (!EXTRA_ENGINES.contains(engine)) {
        EXTRA_ENGINES.add(engine);
      }
      rebuildEffectivePipeline();
    }
  }

  /**
   * Removes an engine added by {@link #addEngine}, but only when it is still present.
   *
   * @param engine the engine to remove
   * @return true when the instance was removed
   */
  public static boolean removeEngine(DecisionEngine engine) {
    if (engine == null) {
      return false;
    }
    synchronized (LOCK) {
      boolean removed = EXTRA_ENGINES.remove(engine);
      if (removed) {
        rebuildEffectivePipeline();
      }
      return removed;
    }
  }

  /**
   * Registers (or replaces, by name) a deterministic rule set contributed by a plugin.
   *
   * <p>The resulting engine is added through {@link #addEngine}, so it runs before the default
   * deterministic floor. A later registration for the same name replaces the earlier engine.
   *
   * @param name the engine name
   * @param baseScore the score before any rule fires
   * @param confirmedAt the score at or above which the verdict is CONFIRMED
   * @param suspiciousAt the score at or above which the verdict is SUSPICIOUS
   * @param rules the rules, or null for none
   * @return the engine that was added
   */
  public static DecisionEngine addSignalRules(
      String name,
      double baseScore,
      double confirmedAt,
      double suspiciousAt,
      List<com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine.SignalRule> rules) {
    // A contributed rule set knows its own domain, not every subject the pipeline sees, so it
    // defers a subject none of its rules scored on to the next engine (the model, then the floor).
    DecisionEngine engine =
        new com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine(
            name, baseScore, confirmedAt, suspiciousAt, rules, true);
    synchronized (LOCK) {
      // A rules engine registered under an existing name replaces the previous one.
      for (DecisionEngine existing : EXTRA_ENGINES) {
        if (existing instanceof com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine
            && name != null
            && name.equals(existing.name())) {
          EXTRA_ENGINES.remove(existing);
          break;
        }
      }
      EXTRA_ENGINES.add(engine);
      rebuildEffectivePipeline();
    }
    return engine;
  }

  /** Rebuilds the composition: contributed engines first, then the installed pipeline. */
  private static void rebuildEffectivePipeline() {
    List<DecisionEngine> engines = new ArrayList<>(EXTRA_ENGINES);
    if (defaultPipeline != null) {
      engines.addAll(defaultPipeline.engines());
    }
    effectivePipeline = engines.isEmpty() ? null : new DecisionPipeline(engines);
  }

  // ===== Named pipelines =====

  /**
   * Registers (or replaces) a named pipeline, so several features can share the base without
   * knowing each other.
   *
   * <p>Registration is meant to happen at plugin initialization through {@link
   * com.github.cc11001100.weavergirl.api.plugin.PluginContext#registerAiDecisionPipeline}, which
   * withdraws it on unload. Calling this directly is not withdrawn automatically.
   *
   * @param name the pipeline name; a null or empty name is ignored
   * @param pipeline the pipeline to register; a null pipeline removes the name
   */
  public static void register(String name, DecisionPipeline pipeline) {
    if (name == null || name.trim().isEmpty()) {
      return;
    }
    if (pipeline == null) {
      NAMED.remove(name);
    } else {
      NAMED.put(name, pipeline);
    }
  }

  /**
   * The pipeline registered under a name, or null when none is.
   *
   * @param name the pipeline name
   * @return the pipeline, or null
   */
  public static DecisionPipeline pipeline(String name) {
    return name == null ? null : NAMED.get(name);
  }

  /**
   * Removes a named pipeline, but only when it is still the instance registered under the name.
   *
   * @param name the pipeline name
   * @param pipeline the instance to remove
   * @return true when that exact instance was removed
   */
  public static boolean unregister(String name, DecisionPipeline pipeline) {
    return name != null && NAMED.remove(name, pipeline);
  }

  /**
   * Judges a subject with the named pipeline.
   *
   * @param name the pipeline name
   * @param subject the subject to judge
   * @return the judgement
   * @throws DecisionException when no pipeline is registered under the name, or no engine can judge
   */
  public static Decision evaluate(String name, Subject subject) throws DecisionException {
    DecisionPipeline pipeline = name == null ? null : NAMED.get(name);
    if (pipeline == null) {
      throw new DecisionException("no decision pipeline registered under '" + name + "'");
    }
    Decision decision = pipeline.evaluate(subject);
    audit(null, name, subject, decision);
    return decision;
  }

  /**
   * Judges a subject with the default pipeline.
   *
   * @param subject the subject to judge
   * @return the judgement
   * @throws DecisionException when no default pipeline is installed, or no engine can judge
   */
  public static Decision evaluate(Subject subject) throws DecisionException {
    DecisionPipeline pipeline = effectivePipeline;
    if (!enabled || pipeline == null) {
      throw new DecisionException(
          enabled ? "no decision pipeline is installed" : "AI is switched off");
    }
    Decision decision = pipeline.evaluate(subject);
    audit(null, null, subject, decision);
    return decision;
  }

  /**
   * Judges a subject with the default pipeline, answering null instead of throwing.
   *
   * <p>This is the shape a hook uses when a judgement failure must not affect the application.
   *
   * @param subject the subject to judge, or null
   * @return the judgement, or null when unavailable or no engine could decide
   */
  public static Decision evaluateOrNull(Subject subject) {
    return evaluateOrNullAs(null, subject);
  }

  /**
   * Judges a subject with the default pipeline, answering null instead of throwing, and records
   * the requesting feature on the audit ring.
   *
   * <p>The signature is {@code (requester, subject)} rather than {@code (subject, requester)} so it
   * cannot be confused with {@link #evaluateOrNull(String, Subject)} at a call site that passes two
   * nulls.
   *
   * @param requester the feature that asked, or null
   * @param subject the subject to judge, or null
   * @return the judgement, or null when unavailable or no engine could decide
   */
  public static Decision evaluateOrNullAs(String requester, Subject subject) {
    if (subject == null) {
      return null;
    }
    DecisionPipeline pipeline = enabled ? effectivePipeline : null;
    Decision decision = null;
    if (pipeline != null) {
      try {
        decision = pipeline.evaluate(subject);
      } catch (DecisionException unavailable) {
        // recorded as a skipped judgement below
      } catch (RuntimeException engineBug) {
        // an engine bug is a skipped judgement, recorded below
      }
    }
    audit(requester, null, subject, decision);
    return decision;
  }

  // ===== Asynchronous evaluation, for the application's thread =====

  /**
   * Judges a subject off the caller's thread and reports the outcome.
   *
   * <p>This is what a hook, a span processor or an alert channel should call: it never blocks on
   * a model, never throws, and reports a dropped task (queue full, no pipeline, every engine
   * failed) through {@link DecisionCallback#onFailure}. Running the judgement on a bounded pool
   * keeps AI from either stalling the host or exhausting it.
   *
   * <p>The callback runs on the facade's worker thread; keep it quick and do not call back into
   * {@link #evaluateAsync} from it, or the bounded queue can wait on itself.
   *
   * @param subject the subject to judge, or null
   * @param callback the callback to report to; a null callback is ignored
   */
  public static void evaluateAsync(final Subject subject, final DecisionCallback callback) {
    if (callback == null) {
      return;
    }
    if (subject == null || !enabled || effectivePipeline == null) {
      callback.onFailure("AI judgement is not available");
      return;
    }
    submit(
        callback::onFailure,
        new Runnable() {
          @Override
          public void run() {
            // The requester is null: the async entry has no name for the caller. A feature that
            // wants its name on the audit ring uses the named overload.
            Decision decision = evaluateOrNull(subject);
            if (decision == null) {
              callback.onFailure("no engine could decide the subject");
            } else {
              callback.onDecision(decision);
            }
          }
        });
  }

  /**
   * Judges a subject off the caller's thread and records the requesting feature on the audit ring.
   *
   * <p>The callback shape is the same as {@link #evaluateAsync(Subject, DecisionCallback)}; this
   * variant exists so a hook, a span processor or a triage listener that has a name can have that
   * name appear next to the verdict at {@code GET /ai/decisions}.
   *
   * @param requester the feature that asked, or null
   * @param subject the subject to judge, or null
   * @param callback the receiver, or null to ignore the outcome
   */
  public static void evaluateAsync(
      final String requester, final Subject subject, final DecisionCallback callback) {
    if (callback == null) {
      return;
    }
    if (subject == null || !enabled || effectivePipeline == null) {
      callback.onFailure("AI judgement is not available");
      return;
    }
    submit(
        callback::onFailure,
        new Runnable() {
          @Override
          public void run() {
            Decision decision = evaluateOrNullAs(requester, subject);
            if (decision == null) {
              callback.onFailure("no engine could decide the subject");
            } else {
              callback.onDecision(decision);
            }
          }
        });
  }

  /**
   * Queues one asynchronous task on the bounded pool, carrying the caller's context when
   * configured, and reporting a full queue through the callback instead of throwing.
   *
   * <p>This is the one place {@code execute} is called, so the context capture, the drop counter
   * and the callback-on-rejection cannot drift between the judging and model-call entries.
   */
  private static void submit(
      final java.util.function.Consumer<String> onRejected, final Runnable task) {
    // Captured here, on the caller's thread, and activated on the worker: a judgement published
    // from the pool then carries the request's trace id. Only a non-empty capture is replayed;
    // nothing to carry is the common case, and activating an empty snapshot only pays to clear.
    final ContextSnapshot snapshot = propagateContext ? ContextSnapshot.capture() : null;
    final boolean carries = snapshot != null && !snapshot.isEmpty();
    offer(
        new Runnable() {
          @Override
          public void run() {
            // Marked for the whole task: the advice skips this thread, so a model call touching a
            // hooked class cannot be intercepted, and cannot reach AI again.
            try (AiThreads.Scope ignoredMark = AiThreads.enterInternalThread()) {
              if (carries) {
                try (ContextScope ignored = snapshot.activate()) {
                  task.run();
                }
              } else {
                task.run();
              }
            }
          }
        },
        onRejected);
  }

  private static void offer(Runnable task, java.util.function.Consumer<String> onRejected) {
    try {
      workers().execute(task);
    } catch (RejectedExecutionException full) {
      DROPPED.incrementAndGet();
      onRejected.accept("AI queue is full");
    }
  }

  /** The worker pool, created on first use so an agent that never calls AI starts no threads. */
  private static ThreadPoolExecutor workers() {
    ThreadPoolExecutor current = workers;
    if (current != null) {
      return current;
    }
    synchronized (LOCK) {
      if (workers == null) {
        workers =
            new ThreadPoolExecutor(
                ASYNC_WORKERS,
                ASYNC_WORKERS,
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(ASYNC_QUEUE_CAPACITY),
                new DaemonThreadFactory());
        // A model call is expensive but not urgent: when the bounded queue is saturated the task
        // is refused rather than delayed indefinitely, and the count is visible in {@link
        // #snapshot()} so an operator sees a deployment that is asking for more AI than it allows.
        workers.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
      }
      return workers;
    }
  }

  /**
   * Records one model call against its requester, for {@code GET /status}.
   *
   * <p>No prompt, reply or credential reaches the stat: a requester, the model name, a call count,
   * a failure count and the accumulated duration.
   */
  private static void recordModelCall(
      String requester, String model, boolean success, long durationMs) {
    String key = requester == null || requester.isEmpty() ? "(unnamed)" : requester;
    ModelStat stat =
        MODEL_STATS.computeIfAbsent(key, unused -> new ModelStat(model == null ? "" : model));
    stat.record(success, durationMs);
  }

  // ===== The audit ring =====

  /**
   * Records one judgement (or a judgement that could not be produced) on the bounded ring.
   *
   * <p>Public so a feature that judged with its own engine (a rule pack, a custom engine) can put
   * that judgement in the same audit trail as the shared pipeline's. A null {@code decision}
   * records an undecided judgement.
   *
   * @param requester the feature that asked, or null
   * @param pipelineName the engine or pack that answered, or null
   * @param subject the subject, or null
   * @param decision the judgement, or null
   */
  public static void audit(
      String requester, String pipelineName, Subject subject, Decision decision) {
    AuditEntry entry =
        new AuditEntry(
            System.currentTimeMillis(),
            requester,
            pipelineName,
            subject == null ? null : subject.getId(),
            subject == null ? null : subject.getCategory(),
            decision);
    synchronized (AUDIT_LOCK) {
      AUDIT.addLast(entry);
      while (AUDIT.size() > AUDIT_CAPACITY) {
        AUDIT.removeFirst();
      }
    }
  }

  /**
   * The most recent judgements, oldest first, at most {@link #auditSize()} of them.
   *
   * @return an ordered, immutable snapshot
   */
  public static List<DecisionRecord> recentDecisions() {
    synchronized (AUDIT_LOCK) {
      List<DecisionRecord> records = new ArrayList<>(AUDIT.size());
      for (AuditEntry entry : AUDIT) {
        records.add(entry.toRecord());
      }
      return Collections.unmodifiableList(records);
    }
  }

  /** @return how many judgements the audit ring holds */
  public static int auditSize() {
    synchronized (AUDIT_LOCK) {
      return AUDIT.size();
    }
  }

  /** Drops the audit ring. For a detach, or for tests. */
  public static void clearAudit() {
    synchronized (AUDIT_LOCK) {
      AUDIT.clear();
    }
  }

  /**
   * The state of the AI bases, for the status endpoint and diagnostics. Names the model and the
   * registered pipelines but never the endpoint's credentials.
   *
   * @return an ordered snapshot
   */
  public static Map<String, Object> snapshot() {
    LlmClient client = llm;
    DecisionPipeline pipeline = effectivePipeline;
    Map<String, Object> state = new LinkedHashMap<>();
    state.put("enabled", enabled);
    state.put("available", client != null && client.isAvailable());
    state.put("model", client == null ? "" : client.model());
    state.put("pipeline", pipeline != null);
    state.put("contributedEngines", EXTRA_ENGINES.size());
    List<String> engineNames = new ArrayList<>();
    if (pipeline != null) {
      for (DecisionEngine engine : pipeline.engines()) {
        engineNames.add(engine.name());
      }
    }
    state.put("engines", engineNames);
    state.put("pipelines", Collections.unmodifiableList(new ArrayList<>(NAMED.keySet())));
    state.put("recentDecisions", auditSize());
    ThreadPoolExecutor pool = workers;
    state.put("queued", pool == null ? 0 : pool.getQueue().size());
    state.put("dropped", DROPPED.get());
    state.put("propagateContext", propagateContext);
    Map<String, Object> models = new LinkedHashMap<>();
    for (Map.Entry<String, ModelStat> entry : MODEL_STATS.entrySet()) {
      ModelStat stat = entry.getValue();
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("model", stat.model);
      row.put("calls", stat.calls.get());
      row.put("failures", stat.failures.get());
      row.put("durationMs", stat.durationMs.get());
      models.put(entry.getKey(), Collections.unmodifiableMap(row));
    }
    state.put("modelCalls", Collections.unmodifiableMap(models));
    return state;
  }

  /**
   * Stops the worker pool and drops the whole installation. For tests and for a full agent detach.
   */
  public static void shutdown() {
    ThreadPoolExecutor pool;
    synchronized (LOCK) {
      pool = workers;
      workers = null;
    }
    if (pool != null) {
      pool.shutdownNow();
    }
    uninstall();
    // A full detach (or a test's teardown) drops everything, including the engines and named
    // pipelines other plugins contributed; a reload of just the capability keeps them.
    synchronized (LOCK) {
      NAMED.clear();
      EXTRA_ENGINES.clear();
      rebuildEffectivePipeline();
    }
    MODEL_STATS.clear();
    DROPPED.set(0);
    enabled = true;
    propagateContext = true;
  }

  /** One judgement on the audit ring, in a form that never holds a Subject's application value. */
  private static final class AuditEntry {
    private final long timestamp;
    private final String requester;
    private final String pipeline;
    private final String subjectId;
    private final String category;
    private final Decision decision;

    AuditEntry(
        long timestamp,
        String requester,
        String pipeline,
        String subjectId,
        String category,
        Decision decision) {
      this.timestamp = timestamp;
      this.requester = requester;
      this.pipeline = pipeline;
      this.subjectId = subjectId;
      this.category = category;
      this.decision = decision;
    }

    DecisionRecord toRecord() {
      return new DecisionRecord(
          timestamp,
          requester,
          pipeline,
          subjectId,
          category,
          decision == null ? null : decision.getVerdict().name(),
          decision == null ? 0.0 : decision.getConfidence(),
          decision != null && decision.isActionable(),
          decision == null ? null : decision.getEngine(),
          decision == null ? null : decision.getRationale(),
          decision == null);
    }
  }

  /**
   * One judgement as an audit trail sees it: when, who asked, which pipeline, the subject's id and
   * category (never its payload), the verdict and the engine's rationale.
   *
   * <p>Immutable.
   *
   * @since 1.2.0
   */
  public static final class DecisionRecord {
    private final long timestamp;
    private final String requester;
    private final String pipeline;
    private final String subjectId;
    private final String category;
    private final String verdict;
    private final double confidence;
    private final boolean actionable;
    private final String engine;
    private final String rationale;
    private final boolean undecided;

    private DecisionRecord(
        long timestamp,
        String requester,
        String pipeline,
        String subjectId,
        String category,
        String verdict,
        double confidence,
        boolean actionable,
        String engine,
        String rationale,
        boolean undecided) {
      this.timestamp = timestamp;
      this.requester = requester;
      this.pipeline = pipeline;
      this.subjectId = subjectId;
      this.category = category;
      this.verdict = verdict;
      this.confidence = confidence;
      this.actionable = actionable;
      this.engine = engine;
      this.rationale = rationale;
      this.undecided = undecided;
    }

    /** @return when the judgement was made */
    public long timestamp() {
      return timestamp;
    }

    /** @return the feature that asked, or null */
    public String requester() {
      return requester;
    }

    /** @return the pipeline name, or null for the default pipeline */
    public String pipeline() {
      return pipeline;
    }

    /** @return the subject's id, or null */
    public String subjectId() {
      return subjectId;
    }

    /** @return the subject's category, or null */
    public String category() {
      return category;
    }

    /** @return the verdict name, or null when the judgement could not be produced */
    public String verdict() {
      return verdict;
    }

    /** @return the confidence, 0 when undecided */
    public double confidence() {
      return confidence;
    }

    /** @return whether the judgement asked for action */
    public boolean actionable() {
      return actionable;
    }

    /** @return the engine that answered, or null */
    public String engine() {
      return engine;
    }

    /** @return the engine's reason, or null */
    public String rationale() {
      return rationale;
    }

    /** @return true when no engine could decide the subject */
    public boolean isUndecided() {
      return undecided;
    }

    @Override
    public String toString() {
      return "DecisionRecord{subject="
          + subjectId
          + ", category="
          + category
          + ", verdict="
          + (undecided ? "(undecided)" : verdict)
          + ", engine="
          + engine
          + ", requester="
          + requester
          + "}";
    }
  }

  /** One requester's model-call totals: name, calls, failures and accumulated duration. */
  private static final class ModelStat {
    private final String model;
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger failures = new AtomicInteger();
    private final java.util.concurrent.atomic.AtomicLong durationMs =
        new java.util.concurrent.atomic.AtomicLong();

    ModelStat(String model) {
      this.model = model;
    }

    void record(boolean success, long elapsed) {
      calls.incrementAndGet();
      if (!success) {
        failures.incrementAndGet();
      }
      durationMs.addAndGet(Math.max(0, elapsed));
    }
  }

  /** Daemon worker threads: a pending judgement must never keep the JVM alive. */
  private static final class DaemonThreadFactory implements ThreadFactory {
    private final AtomicInteger sequence = new AtomicInteger();

    @Override
    public Thread newThread(Runnable runnable) {
      Thread thread = new Thread(runnable, "weavergirl-ai-" + sequence.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    }
  }
}
