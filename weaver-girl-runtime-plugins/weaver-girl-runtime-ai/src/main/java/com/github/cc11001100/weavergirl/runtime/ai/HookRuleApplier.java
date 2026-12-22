package com.github.cc11001100.weavergirl.runtime.ai;

import com.github.cc11001100.weavergirl.api.ai.AiControlService;
import com.github.cc11001100.weavergirl.api.interceptor.CatchInterceptor;
import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.FieldMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.CatchPointcut;
import com.github.cc11001100.weavergirl.api.pointcut.FieldPointcut;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression;
import com.github.cc11001100.weavergirl.api.pointcut.PointcutParser;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Applies one parsed {@link HookPrompt} action through the base's own registry and matchers.
 *
 * <p>Everything the model produces is treated as untrusted input: a pointcut is parsed with the
 * base's {@link PointcutParser} (which rejects malformed expressions), a field selector must name a
 * class and field, an exception type must load as a {@code Throwable} subclass. The result is an
 * ordinary {@link InterceptorDefinition}, so a hook the AI created is indistinguishable from one a
 * plugin or a YAML file registered — it obeys the same lifecycle, the same circuit breaker, the
 * same isolation, and the same {@code unregister}.
 *
 * <p>Every applied change invalidates the dispatch snapshot and asks the agent to retransform its
 * loaded classes (the hook the agent installs on {@link InterceptorHolder}); without that a new
 * definition would only take effect on classes that had not loaded yet.
 *
 * @since 1.2.0
 */
final class HookRuleApplier {

  private static final Logger log = LoggerFactory.getLogger(HookRuleApplier.class);

  /**
   * The number of existing definitions, for the model's "existing hooks" context.
   *
   * @return the registered names, comma-joined, or an empty string
   */
  static String registeredNames() {
    InterceptorRegistry registry = InterceptorHolder.getRegistry();
    if (registry == null) {
      return "";
    }
    StringBuilder names = new StringBuilder();
    for (InterceptorDefinition definition : registry.getAllDefinitions()) {
      if (names.length() > 0) {
        names.append(", ");
      }
      names.append(definition.getName());
    }
    return names.toString();
  }

  /**
   * Applies one parsed action.
   *
   * @param parsed the parsed model answer
   * @param generated the raw model text, carried into the result for audit
   * @return the outcome; never null, never throws
   */
  static AiControlService.Result apply(HookPrompt.Parsed parsed, String generated) {
    if (parsed == null || !parsed.isPresent()) {
      return AiControlService.Result.failed(
          null, "the model did not produce an action this agent recognizes");
    }
    try {
      switch (parsed.action()) {
        case ADD_HOOK:
          return addHook(parsed, generated);
        case ADD_FIELD_HOOK:
          return addFieldHook(parsed, generated);
        case ADD_CATCH_HOOK:
          return addCatchHook(parsed, generated);
        case REMOVE_HOOK:
          return removeHook(parsed, generated);
        case LIST_HOOKS:
          return listHooks(parsed, generated);
        case STATUS:
          return status(parsed, generated);
        default:
          return AiControlService.Result.failed(
              parsed.action().name(), "unsupported action " + parsed.action());
      }
    } catch (Throwable failure) {
      // A malformed pointcut, an unloadable exception type, a registry refusal: answer a failed
      // result, never let it escape into the HTTP handler.
      return AiControlService.Result.failed(parsed.action().name(), failure.getMessage());
    }
  }

  private static AiControlService.Result addHook(HookPrompt.Parsed parsed, String generated) {
    String pointcutText = parsed.field("pointcut");
    if (pointcutText == null || pointcutText.isEmpty()) {
      return AiControlService.Result.failed("ADD_HOOK", "ADD_HOOK needs a 'pointcut'");
    }
    PointcutExpression expression = PointcutParser.getInstance().parse(pointcutText);
    Pointcut pointcut = expression.toPointcut();
    String name = hookName(parsed);
    String refusal = review(name, pointcutText, null, null, "STANDARD");
    if (refusal != null) {
      return AiControlService.Result.failed("ADD_HOOK", refusal);
    }
    InterceptorRegistry registry = registryOrFail();
    Interceptor interceptor = new LoggingInterceptor(name);
    InterceptorDefinition definition =
        new InterceptorDefinition(name, pointcut, interceptor, 0);
    registry.register(definition);
    retransform();
    return AiControlService.Result.ok(
        "ADD_HOOK", "registered hook '" + name + "' on " + pointcutText,
        describe(definition), generated);
  }

  private static AiControlService.Result addFieldHook(HookPrompt.Parsed parsed, String generated) {
    String className = parsed.field("className");
    String fieldName = parsed.field("fieldName");
    if (className == null || className.isEmpty() || fieldName == null || fieldName.isEmpty()) {
      return AiControlService.Result.failed(
          "ADD_FIELD_HOOK", "ADD_FIELD_HOOK needs 'className' and 'fieldName'");
    }
    String name = hookName(parsed);
    String refusal = review(name, null, className, fieldName, "FIELD");
    if (refusal != null) {
      return AiControlService.Result.failed("ADD_FIELD_HOOK", refusal);
    }
    InterceptorRegistry registry = registryOrFail();
    FieldPointcut fieldPointcut =
        FieldPointcut.inClass(ClassMatcher.byName(className), FieldMatcher.byName(fieldName));
    Interceptor interceptor = new FieldLoggingInterceptor(name, fieldPointcut);
    // A field definition carries the field matcher and AdviceMode.FIELD so the transformer weaves
    // getfield/putfield; the field interceptor's fieldPointcuts() carries the same selector.
    InterceptorDefinition definition =
        new InterceptorDefinition(
            name,
            fieldPointcut.getMethodPointcut(),
            interceptor,
            0,
            InterceptorDefinition.AdviceMode.FIELD,
            false,
            fieldPointcut.getFieldMatcher(),
            null);
    registry.register(definition);
    retransform();
    return AiControlService.Result.ok(
        "ADD_FIELD_HOOK",
        "registered field hook '" + name + "' on " + className + "." + fieldName,
        describe(definition),
        generated);
  }

  private static AiControlService.Result addCatchHook(HookPrompt.Parsed parsed, String generated) {
    String pointcutText = parsed.field("pointcut");
    String exceptionType = parsed.field("exceptionType");
    if (exceptionType == null || exceptionType.isEmpty()) {
      exceptionType = "java.lang.Throwable";
    }
    String name = hookName(parsed);
    Pointcut pointcut =
        pointcutText == null || pointcutText.isEmpty()
            ? new Pointcut(ClassMatcher.any(), com.github.cc11001100.weavergirl.api.matcher
                .MethodMatcher.any())
            : PointcutParser.getInstance().parse(pointcutText).toPointcut();
    String refusal = review(name, pointcutText, null, exceptionType, "CATCH");
    if (refusal != null) {
      return AiControlService.Result.failed("ADD_CATCH_HOOK", refusal);
    }
    InterceptorRegistry registry = registryOrFail();
    Interceptor catchInterceptor = new CatchLoggingInterceptor(name, pointcut, exceptionType);
    InterceptorDefinition definition =
        new InterceptorDefinition(
            name,
            pointcut,
            catchInterceptor,
            0,
            InterceptorDefinition.AdviceMode.CATCH,
            false,
            null,
            exceptionType);
    registry.register(definition);
    retransform();
    return AiControlService.Result.ok(
        "ADD_CATCH_HOOK",
        "registered catch hook '" + name + "' for " + exceptionType,
        describe(definition),
        generated);
  }

  private static AiControlService.Result removeHook(HookPrompt.Parsed parsed, String generated) {
    String name = parsed.field("name");
    if (name == null || name.isEmpty()) {
      return AiControlService.Result.failed("REMOVE_HOOK", "REMOVE_HOOK needs a 'name'");
    }
    InterceptorRegistry registry = registryOrFail();
    boolean removed = registry.unregister(name);
    if (removed) {
      retransform();
      return AiControlService.Result.ok(
          "REMOVE_HOOK", "removed hook '" + name + "'", null, generated);
    }
    return AiControlService.Result.failed(
        "REMOVE_HOOK", "no hook named '" + name + "' is registered");
  }

  private static AiControlService.Result listHooks(HookPrompt.Parsed parsed, String generated) {
    InterceptorRegistry registry = InterceptorHolder.getRegistry();
    StringBuilder detail = new StringBuilder();
    int count = 0;
    if (registry != null) {
      for (InterceptorDefinition definition : registry.getAllDefinitions()) {
        if (count > 0) {
          detail.append('\n');
        }
        detail.append(describe(definition));
        count++;
      }
    }
    return AiControlService.Result.ok(
        "LIST_HOOKS", count + " hook(s) registered", detail.toString(), generated);
  }

  private static AiControlService.Result status(HookPrompt.Parsed parsed, String generated) {
    InterceptorRegistry registry = InterceptorHolder.getRegistry();
    int count = registry == null ? 0 : registry.getAllDefinitions().size();
    String note = parsed.field("note");
    String summary = "agent up, " + count + " hook(s) registered";
    if (note != null && !note.isEmpty()) {
      summary = summary + " (note: " + note + ")";
    }
    return AiControlService.Result.ok("STATUS", summary, null, generated);
  }

  private static String hookName(HookPrompt.Parsed parsed) {
    String name = parsed.field("name");
    if (name != null && !name.trim().isEmpty()) {
      return name.trim();
    }
    return "ai-hook-" + System.currentTimeMillis();
  }

  private static String describe(InterceptorDefinition definition) {
    StringBuilder out = new StringBuilder();
    out.append(definition.getName())
        .append(" mode=")
        .append(definition.getAdviceMode());
    if (definition.getPointcut() != null) {
      out.append(" pointcut=").append(definition.getPointcut().toString());
    }
    return out.toString();
  }

  private static InterceptorRegistry registryOrFail() {
    InterceptorRegistry registry = InterceptorHolder.getRegistry();
    if (registry == null) {
      throw new IllegalStateException("the agent is not installed; no registry to register into");
    }
    return registry;
  }

  /**
   * Asks the installed governance reviewer about a proposal, if a governance plugin installed one.
   *
   * <p>The reviewer slot lives in core (parent-first), so a governance plugin's judgement is
   * reachable here without this plugin depending on its classes. No reviewer means no
   * extra check: the pointcut parser and the matchers, which already ran, are the validation. A
   * reviewer that throws is treated as "no opinion" rather than "refuse", so an audit layer can
   * never block an otherwise valid hook by failing.
   *
   * @param hookName the name the proposal would register under
   * @param pointcut the pointcut text, or null for a field proposal
   * @param className the field proposal's class, or null
   * @param detail the field or exception type, or null
   * @param adviceMode the mode name recorded in the reviewer's subject
   * @return a refusal reason, or null when the proposal may go ahead
   */
  private static String review(
      String hookName, String pointcut, String className, String detail, String adviceMode) {
    try {
      com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.AiHookReviewer reviewer =
          com.github.cc11001100.weavergirl.core.ai.AiHookReviewerHolder.get();
      if (reviewer == null) {
        return null;
      }
      return reviewer.review(hookName, pointcut, className, detail, adviceMode);
    } catch (Throwable reviewerBug) {
      // An audit layer must never be the reason a valid hook is lost.
      return null;
    }
  }

  /** Drops the dispatch snapshot and retransforms loaded classes so the change takes effect now. */
  private static void retransform() {
    InterceptorHolder.invalidateSnapshot();
    Runnable hook = InterceptorHolder.getRetransformHook();
    if (hook != null) {
      try {
        hook.run();
      } catch (Throwable ignored) {
        // A retransform that cannot run leaves the change apply-on-next-load; never throw.
      }
    } else {
      log.info("AI applied a hook; no retransform hook installed, it applies to classes loaded later");
    }
  }

  /**
   * A no-side-effect-tunable interceptor that logs an event when the woven method runs.
   *
   * <p>It does nothing but publish a structured event, so a hook the AI created cannot change the
   * application's behaviour. A product that wants the AI hook to <em>do</em> something plugs its
   * own advice in; the AI layer's job is to name the join point, not to run arbitrary code.
   */
  private static final class LoggingInterceptor implements Interceptor {
    private final String name;

    LoggingInterceptor(String name) {
      this.name = name;
    }

    @Override
    public void before(MethodInvocation invocation) {
      publish(invocation);
    }

    private void publish(MethodInvocation invocation) {
      com.github.cc11001100.weavergirl.api.event.InterceptorEvent event =
          com.github.cc11001100.weavergirl.api.event.InterceptorEvent.builder()
              .type("ai-hook")
              .plugin(name)
              .className(invocation.getTargetClass() == null
                  ? null
                  : invocation.getTargetClass().getName())
              .methodName(invocation.getMethodName())
              .build();
      com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher.getInstance()
          .publish(event);
    }
  }

  /** A field-access hook the AI registered; routes reads/writes through the FieldInterceptor path. */
  private static final class FieldLoggingInterceptor
      implements Interceptor, com.github.cc11001100.weavergirl.api.interceptor.FieldInterceptor {
    private final String name;
    private final FieldPointcut[] pointcuts;

    FieldLoggingInterceptor(String name, FieldPointcut fieldPointcut) {
      this.name = name;
      this.pointcuts = new FieldPointcut[] {fieldPointcut};
    }

    @Override
    public FieldPointcut[] fieldPointcuts() {
      // The transformer's field-planner reads the interceptor's pointcuts (not the definition's
      // field matcher) to build the instruction-level plans, so the selector must be here.
      return pointcuts;
    }

    @Override
    public void onFieldGet(
        com.github.cc11001100.weavergirl.api.interceptor.FieldInvocation invocation,
        Object originalValue) {
      publish(invocation);
    }

    @Override
    public void onFieldSet(
        com.github.cc11001100.weavergirl.api.interceptor.FieldInvocation invocation,
        Object target,
        Object originalValue) {
      publish(invocation);
    }

    private void publish(com.github.cc11001100.weavergirl.api.interceptor.FieldInvocation invocation) {
      com.github.cc11001100.weavergirl.api.event.InterceptorEvent event =
          com.github.cc11001100.weavergirl.api.event.InterceptorEvent.builder()
              .type("ai-field-hook")
              .plugin(name)
              .methodName(invocation == null ? null : invocation.getFieldName())
              .build();
      com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher.getInstance()
          .publish(event);
    }
  }

  /** A catch hook the AI registered; logs when a matched method exits with the exception. */
  private static final class CatchLoggingInterceptor
      implements Interceptor, CatchInterceptor {
    private final String name;
    private final CatchPointcut catchPointcut;

    CatchLoggingInterceptor(String name, Pointcut pointcut, String exceptionType) {
      this.name = name;
      this.catchPointcut = new CatchPointcut(pointcut, exceptionType);
    }

    @Override
    public CatchPointcut[] catchPointcuts() {
      return new CatchPointcut[] {catchPointcut};
    }

    @Override
    public void onCatch(com.github.cc11001100.weavergirl.api.interceptor.CatchInvocation invocation) {
      com.github.cc11001100.weavergirl.api.event.InterceptorEvent event =
          com.github.cc11001100.weavergirl.api.event.InterceptorEvent.builder()
              .type("ai-catch-hook")
              .plugin(name)
              .className(invocation.getTargetClass() == null
                  ? null
                  : invocation.getTargetClass().getName())
              .methodName(invocation.getMethodName())
              .attribute("exception", invocation.getCaughtException() == null
                  ? "" : invocation.getCaughtException().getClass().getName())
              .build();
      com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher.getInstance()
          .publish(event);
    }
  }

  /**
   * Whether the FieldInterceptor path is even reachable. Kept as a small probe for tests; the
   * production path is the registry's own dispatch.
   */
  static boolean hasFieldSupport() {
    InterceptorRegistry registry = InterceptorHolder.getRegistry();
    if (registry == null) {
      return false;
    }
    List<InterceptorDefinition> all = registry.getAllDefinitions();
    for (InterceptorDefinition definition : all) {
      if (definition.getAdviceMode() == InterceptorDefinition.AdviceMode.FIELD) {
        return true;
      }
    }
    return false;
  }
}
