package com.github.cc11001100.weavergirl.runtime.aigov;

import com.github.cc11001100.weavergirl.api.ai.decision.Decision;
import com.github.cc11001100.weavergirl.api.ai.decision.Subject;
import com.github.cc11001100.weavergirl.api.ai.decision.Verdict;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;import com.github.cc11001100.weavergirl.api.plugin.WeaverPlugin;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Applies the shared AI bases where a governance decision has an authority.
 *
 * <p>The AI capability plugin ({@code weaver-girl-runtime-ai}) installs the model client and the
 * decision pipeline into {@link AiServices}; this plugin consumes both from the API module and adds
 * two things that sit on top of them:
 *
 * <ul>
 *   <li><b>A reviewer for agent-applied hooks.</b> When an instruction becomes a hook (through
 *       {@code POST /ai/command}, the runtime-ai plugin's only writer), the proposed definition is
 *       judged by the deterministic floor <em>before</em> it is registered. A hook that would
 *       intercept the agent's own classes, or the JDK core, is refused; REGISTERED is decided by
 *       the audit rules, and the judgement is attached to the result. This is the safety half of
 *       letting a model write into the registry.
 *   <li><b>Triage of incident events.</b> Finds, alerts and faults are turned into a
 *       {@link Subject}, judged off the application's thread by the shared pipeline (model first,
 *       deterministic floor last), and the judgement is published as one {@code ai-decision} event,
 *       so a product's alert channel or audit trail sees a verdict without a model call of its
 *       own.
 * </ul>
 *
 * <p>Both features are off unless their key is set, so shipping the jar costs nothing:
 *
 * <ul>
 *   <li>{@code aiReviewHooks=true} — the hook reviewer (needs only a decision pipeline; no model
 *       credentials are required, because the audit rules and the floor are deterministic).
 *   <li>{@code aiTriage=true} — incident triage, off by default.
 *   <li>{@code aiTriageEvents} — a comma-separated event type list, defaulting to
 *       {@code iast-finding,slow-query,http-request} and any type ending in {@code -error}.
 * </ul>
 *
 * <p><b>No key in logs, ever.</b> Neither feature reads or logs credentials; the model call is the
 * installed client's, and its failures already report only the endpoint's host and status.
 *
 * @since 1.2.0
 */
public class AiGovernancePlugin implements WeaverPlugin {

  /** The plugin name; also the {@code plugin} field of every event it publishes. */
  static final String NAME = "ai-governance";

  private static final Logger log = LoggerFactory.getLogger(AiGovernancePlugin.class);

  /** Key that turns on the hook reviewer. */
  static final String KEY_REVIEW_HOOKS = "aiReviewHooks";

  /** Key that turns on incident triage. */
  static final String KEY_TRIAGE = "aiTriage";

  /** Key that selects which event types triage judges. */
  static final String KEY_TRIAGE_EVENTS = "aiTriageEvents";

  /** The default event types triage judges. */
  static final String DEFAULT_TRIAGE_EVENTS =
      "iast-finding,slow-query,http-request";

  /** A declarative rule pack triage runs before the model, so it can judge with no credentials. */
  static final String KEY_TRIAGE_RULES = "aiTriageRules";

  /** The triage pipeline's registered name; a product can add its own rules under this name. */
  static final String TRIAGE_PIPELINE = "ai-governance-triage";

  private final String pluginName;

  private HookReviewer reviewer;
  private IncidentTriage triage;
  /** The triage pipeline this plugin registered, so destroy() withdraws only its own instance. */
  private com.github.cc11001100.weavergirl.api.ai.decision.DecisionPipeline triagePipeline;

  /**
   * Creates a plugin with the default name. A product that supplies its own configuration section
   * uses {@link #AiGovernancePlugin(String)}.
   */
  public AiGovernancePlugin() {
    this(NAME);
  }

  /**
   * Creates a plugin reading its keys under {@code pluginName}.
   *
   * @param pluginName the configuration section and the event plugin name
   */
  public AiGovernancePlugin(String pluginName) {
    this.pluginName = pluginName == null || pluginName.trim().isEmpty() ? NAME : pluginName.trim();
  }

  @Override
  public String name() {
    return pluginName;
  }

  @Override
  public boolean isEnabled(PluginContext context) {
    return context.getConfigBoolean(KEY_REVIEW_HOOKS, false)
        || context.getConfigBoolean(KEY_TRIAGE, false);
  }

  @Override
  public void init(PluginContext context) {
    // init() runs before isEnabled(). With neither key set there is nothing to wire.
    if (!isEnabled(context)) {
      return;
    }
    if (context.getConfigBoolean(KEY_REVIEW_HOOKS, false)) {
      reviewer = new HookReviewer();
      // The hook command endpoint (core, parent-first) reads the process-wide slot, so a product
      // gets a reviewed hook without the runtime-ai plugin knowing this plugin exists.
      if (com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.install(reviewer)) {
        log.info("AI hook review is on: model-proposed hooks are judged before registration");
      }
    } else {
      log.info("AI hook review is off; model-proposed hooks are registered unchecked");
    }
    if (context.getConfigBoolean(KEY_TRIAGE, false)) {
      String types = context.getConfig(KEY_TRIAGE_EVENTS, DEFAULT_TRIAGE_EVENTS);
      // A rule pack judges deterministically before the model, so triage can run with no
      // credentials at all: only the pack's signals decide, and the shared pipeline is the fallback.
      com.github.cc11001100.weavergirl.api.ai.decision.RuleSet ruleSet = null;
      String pack = context.getConfig(KEY_TRIAGE_RULES);
      if (pack != null && !pack.trim().isEmpty()) {
        try {
          ruleSet = com.github.cc11001100.weavergirl.api.ai.decision.RuleSet.parse(pack);
        } catch (IllegalArgumentException malformed) {
          log.warn("aiTriageRules is malformed and was ignored: {}", malformed.getMessage());
        }
      }
      triage = new IncidentTriage(pluginName, types, ruleSet);
      context.registerEventListener(triage);
      // The TriagePipeline constant named a pipeline nobody registered. Publishing it makes the
      // triage rules reachable by name — a product can call AiServices.evaluate(TRIAGE_PIPELINE, s)
      // to get the same judgement — and the plugin context withdraws it on unload by identity.
      triagePipeline =
          ruleSet == null
              ? null
              : new com.github.cc11001100.weavergirl.api.ai.decision.DecisionPipeline(
                  ruleSet.engine());
      if (triagePipeline != null) {
        context.registerAiDecisionPipeline(TRIAGE_PIPELINE, triagePipeline);
      }
      log.info(
          "AI incident triage is on for event types: {} (rule pack: {})",
          triage.eventTypes(),
          ruleSet == null ? "none" : ruleSet.name());
    }
  }

  @Override
  public void registerInterceptors(InterceptorRegistry registry) {
    // No static interceptors: the plugin listens to events and reviews a proposal.
  }

  @Override
  public void destroy() {
    // Uninstall only when the slot is still ours: a replacement installed later stays.
    if (reviewer != null) {
      com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.uninstall(reviewer);
      reviewer = null;
    }
    if (triagePipeline != null) {
      com.github.cc11001100.weavergirl.api.ai.AiServices.unregister(
          TRIAGE_PIPELINE, triagePipeline);
      triagePipeline = null;
    }
    if (triage != null) {
      // The agent's PluginContext withdraws the listener it registered, but a direct registration
      // would not be; removing here keeps a destroy() without an owning context quiet too.
      com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher.getInstance()
          .removeListener(triage);
      triage = null;
    }
  }

  // ===== The hook reviewer =====

  /**
   * Judges a proposed interceptor definition before the runtime-ai plugin registers it.
   *
   * <p>The audit rules score what the base cannot enforce by itself: a pointcut that names the
   * agent's own namespace, or one that matches every JDK class, is an accident (or a
   * mis-instruction) that would either weave the agent into its own advice or drown the host in
   * interception. Such a proposal is refused with the rule's reason. Everything else passes and is
   * recorded, so the management response can show what was applied and why.
   */
  static final class HookReviewer
      implements com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.AiHookReviewer {

    /**
     * The witness floor shared by the reviewer and the triage pipeline: auditable, reproducible.
     *
     * <p>The thresholds are low because any single audit rule is already a refusal — the weights
     * exist only to express that one rule is enough. {@code 0.3} keeps the JDK-core rule (0.5) and
     * the blanket rule (0.35) at CONFIRMED on their own.
     */
    private final com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine auditRules;

    HookReviewer() {
      this.auditRules = new com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine(
          "ai-hook-audit", 0.0, 0.3, 0.1, auditRuleList());
    }

    @Override
    public String review(
        String hookName, String pointcut, String className, String fieldName, String adviceMode) {
      String mode = adviceMode == null ? "STANDARD" : adviceMode;
      // The exception type is not a weaving target: a catch hook may legitimately name
      // java.lang.Throwable. It is carried as a signal, never in the description or the payload,
      // so the JDK-core rule does not fire on it.
      String exceptionType = "CATCH".equalsIgnoreCase(mode) ? fieldName : null;
      String description =
          "An agent-applied interceptor: mode="
              + mode
              + ", pointcut="
              + (pointcut == null ? "(none)" : pointcut)
              + ", className="
              + (className == null ? "(none)" : className)
              + ", fieldName="
              + (exceptionType != null
                  ? "(catch on " + exceptionType + ")"
                  : (fieldName == null ? "(none)" : fieldName));
      Subject subject =
          Subject.builder()
              .id(hookName == null ? "ai-hook" : hookName)
              .category("hook")
              .description(description)
              .payload(pointcut)
              .signal("pointcut", pointcut == null ? "" : pointcut)
              .signal("className", className == null ? "" : className)
              .signal("fieldName", fieldName == null ? "" : fieldName)
              .signal("exceptionType", exceptionType == null ? "" : exceptionType)
              .signal("adviceMode", mode)
              .build();
      // The audit rules are deterministic and always decide, so a reviewer never needs a model.
      Decision decision;
      try {
        decision = auditRules.evaluate(subject);
      } catch (RuntimeException rulesBug) {
        // A reviewer that throws must not refuse a hook: the base's own parser already validated
        // the pointcut, and an audit layer is advisory here.
        return null;
      }
      if (decision != null && decision.getVerdict() == Verdict.CONFIRMED) {
        return "the hook reviewer refused '" + subject.getId() + "': "
            + (decision.getRationale() == null ? "audit rules fired" : decision.getRationale());
      }
      return null;
    }

    /**
     * The audit rules, in the order a reason should read. Each returns 0 when the proposal is fine.
     *
     * @return the rules
     */
    private java.util.List<com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine
            .SignalRule> auditRuleList() {
      final java.util.List<com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine
              .SignalRule>
          rules =
              new java.util.ArrayList<
                  com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine.SignalRule>();
      rules.add(
          new com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine.SignalRule() {
            @Override
            public double weight(Subject subject) {
              return namesAgentNamespace(subject) ? 0.8 : 0.0;
            }

            @Override
            public String reason(Subject subject) {
              return "the pointcut names the agent's own classes; weaving them corrupts the advice";
            }
          });
      rules.add(
          new com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine.SignalRule() {
            @Override
            public double weight(Subject subject) {
              return matchesJdkCore(subject) ? 0.5 : 0.0;
            }

            @Override
            public String reason(Subject subject) {
              return "the pointcut matches JDK core classes, which would weave the host's runtime";
            }
          });
      rules.add(
          new com.github.cc11001100.weavergirl.api.ai.decision.SignalRuleEngine.SignalRule() {
            @Override
            public double weight(Subject subject) {
              return matchesEverything(subject) ? 0.35 : 0.0;
            }

            @Override
            public String reason(Subject subject) {
              return "the pointcut has no target narrower than every method, so it would "
                  + "intercept the whole host";
            }
          });
      return rules;
    }

    /**
     * Whether the proposal names the agent's own package, in a pointcut or in a class selector.
     *
     * @param subject the proposal
     * @return true when the agent's namespace appears
     */
    static boolean namesAgentNamespace(Subject subject) {
      String haystack = lower(subject.getPayload() + " " + subject.getDescription());
      return haystack.contains("weavergirl.")
          || haystack.contains("com.github.cc11001100.weavergirl")
          || haystack.contains("net.bytebuddy");
    }

    /**
     * Whether the proposal names a {@code java.*}/{@code javax.*}/{@code jdk.*}/{@code sun.*}
     * class. A pointcut also matches by package wildcard, so {@code execution(* java..*(..))} and
     * {@code within(java.lang)} both count.
     *
     * <p>What the proposal selects is the pointcut (or, for a field proposal, the class selector).
     * The description is not scanned: it deliberately mentions a catch hook's exception type, and
     * {@code java.lang.Throwable} there is a legitimate catch target, not a blanket JDK weave.
     *
     * @param subject the proposal
     * @return true when a JDK core package is targeted
     */
    static boolean matchesJdkCore(Subject subject) {
      String entry = lower(subject.getPayload());
      return entry.contains("java..")
          || entry.contains("javax..")
          || entry.contains("jdk..")
          || entry.contains("sun..")
          || entry.contains("java.lang.")
          || entry.contains("java.util.")
          || entry.contains("java.io.")
          || entry.contains("javax.servlet")
          || entry.contains("java.nio.")
          || entry.contains("java.net.")
          || entry.contains("java.security.");
    }

    /**
     * Whether the pointcut selects every class and every method, or is absent so the applier
     * falls back to its catch-all.
     *
     * <p>A catch hook with no pointcut is a legitimate observation on every exception, so it is not
     * treated as an accidental blanket. A standard or field hook with no selector is.
     *
     * @param subject the proposal
     * @return true when the proposal has no narrower target
     */
    static boolean matchesEverything(Subject subject) {
      String mode = String.valueOf(subject.getSignals().get("adviceMode"));
      if ("CATCH".equalsIgnoreCase(mode)) {
        // A catch hook with no pointcut observes every exception: legitimate.
        return false;
      }
      String className = String.valueOf(subject.getSignals().get("className"));
      if ("FIELD".equalsIgnoreCase(mode)) {
        // A field hook has no pointcut; its target is the class selector.
        String target = className == null ? "" : className.trim();
        return target.isEmpty() || "any".equalsIgnoreCase(target) || "**".equals(target);
      }
      String payload = subject.getPayload() == null ? "" : subject.getPayload().trim();
      if (payload.isEmpty()) {
        // A standard hook with no pointcut is refused by the applier itself. Recording it here
        // keeps the reviewer's answer the same as the applier's, rather than letting it pass.
        return true;
      }
      String normalized = lower(payload.replace(" ", ""));
      return normalized.equals("execution(*(..))")
          || normalized.equals("execution(**(..))")
          || normalized.equals("execution(*..*(..))")
          || normalized.equals("execution(*..**(..))")
          || normalized.equals("*")
          || normalized.equals("within(*)");
    }

    private static String lower(String value) {
      return value == null ? "" : value.toLowerCase(java.util.Locale.ROOT);
    }
  }
}
