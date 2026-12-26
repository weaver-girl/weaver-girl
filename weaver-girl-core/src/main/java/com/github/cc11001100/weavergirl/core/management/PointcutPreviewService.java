package com.github.cc11001100.weavergirl.core.management;

import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression;
import com.github.cc11001100.weavergirl.api.pointcut.PointcutParser;
import com.github.cc11001100.weavergirl.api.pointcut.PointcutPreviewResult;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.core.transformer.SelfWeavePlanner;
import com.github.cc11001100.weavergirl.weave.MethodWeaver;
import com.github.cc11001100.weavergirl.weave.SelfTransformer;
import java.util.ArrayList;
import java.util.List;

/**
 * Answers "what would this pointcut weave?" for the REST endpoint and for {@code
 * PluginContext.previewPointcut}.
 *
 * <p>The decision is the engine's own: the expression is registered as one definition in a
 * throwaway registry of the caller's definitions plus that one, and each candidate class is run
 * through {@link SelfWeavePlanner#preview}, which compiles the same plan set the transform path
 * compiles. No matching rule is duplicated here; a preview that re-implemented matching would drift
 * from the weave, which is exactly the defect a separate preview tool in a sibling repository was
 * carrying.
 *
 * <p>What this class adds is the framing: it turns the engine's internal "no plans" into the three
 * answers an operator needs to distinguish (nothing selects the class / this agent never rewrites
 * it / its class file is unreadable), and it walks the expression tree to report the parts of the
 * selection that no class file can decide — a class-level annotation, or a condition evaluated per
 * call.
 *
 * <p>It never defines a class. Class files are opened as resources, so a type whose static
 * initializer would throw or would touch the world can be previewed safely, and a type that is not
 * on the class path yet can still be asked about.
 *
 * @since 1.2.0
 */
public final class PointcutPreviewService {

  /** The most candidates one preview answers: an endpoint is a diagnostic, not a scanner. */
  public static final int MAX_CLASSES = 512;

  private static final String PREVIEW_DEFINITION_NAME = "<pointcut-preview>";

  private PointcutPreviewService() {}

  /**
   * Previews one expression against the given classes.
   *
   * @param expression the expression, as {@code PointcutParser} accepts it
   * @param classNames the dotted candidate names
   * @param loader the loader to read class files from, or null for the context loader
   * @param registry the definitions the engine currently holds, or null for none
   * @return the answer, never null; {@link PointcutPreviewResult#error()} carries a rejected
   *     expression instead of throwing it at the HTTP layer
   */
  public static PointcutPreviewResult preview(
      String expression,
      List<String> classNames,
      ClassLoader loader,
      InterceptorRegistry registry) {
    if (expression == null || expression.trim().isEmpty()) {
      return PointcutPreviewResult.failed(expression, "missing pointcut expression");
    }
    PointcutExpression parsed;
    try {
      parsed = PointcutParser.getInstance().parse(expression);
    } catch (IllegalArgumentException rejected) {
      // The parser's message names the offending form (a syntax error, an if() the evaluator
      // cannot parse). Handing it on verbatim is the point: an empty result would look like
      // "matches nothing", which is the silent failure this endpoint exists to end.
      return PointcutPreviewResult.failed(expression, rejected.getMessage());
    } catch (Throwable unexpected) {
      return PointcutPreviewResult.failed(
          expression, "the expression could not be parsed: " + unexpected);
    }
    ClassLoader defining = loader != null ? loader : Thread.currentThread().getContextClassLoader();
    List<String> candidates = classNames == null ? new ArrayList<String>() : classNames;
    if (candidates.isEmpty()) {
      return PointcutPreviewResult.failed(expression, "no class names were given");
    }
    if (candidates.size() > MAX_CLASSES) {
      return PointcutPreviewResult.failed(
          expression,
          "at most " + MAX_CLASSES + " class names per preview, got " + candidates.size());
    }

    // The definition being asked about, in a throwaway registry of its own. Only the asked
    // expression contributes to the plan set, so "matchedMethods" is unambiguously its answer; the
    // live registry is consulted separately (never copied, and never initialized) for the
    // competing-definitions note below. A preview can therefore neither fire a hook, re-run a
    // plugin's initialize(), nor change dispatch, no matter what is registered at the time.
    DefaultInterceptorRegistry previewRegistry = new DefaultInterceptorRegistry();
    previewRegistry.register(
        new InterceptorDefinition(
            PREVIEW_DEFINITION_NAME,
            parsed.toPointcut(),
            new PreviewInterceptor(),
            0));
    // The throwaway registry's own async reload hooks and lifecycle events are not involved; the
    // registration above runs the security policy of the empty registry, which allows by default.

    List<PointcutPreviewResult.MethodMatch> methods = new ArrayList<>();
    List<PointcutPreviewResult.ClassNote> notes = new ArrayList<>();
    boolean runtimeOnly = false;
    boolean undecidable = false;
    for (int i = 0; i < candidates.size(); i++) {
      String candidate = candidates.get(i);
      if (candidate == null || candidate.trim().isEmpty()) {
        continue;
      }
      String dotted = candidate.trim();
      String internal = dotted.replace('.', '/');
      if (SelfTransformer.mustNotRewrite(internal)
          || SelfWeavePlanner.isEngineOwnClass(dotted)) {
        notes.add(
            new PointcutPreviewResult.ClassNote(
                dotted,
                PointcutPreviewResult.ClassNote.Status.EXCLUDED,
                "this agent never rewrites this class (JDK internals, build/test tooling, or the"
                    + " agent's own packages)"));
        continue;
      }
      SelfWeavePlanner.Preview preview = SelfWeavePlanner.preview(previewRegistry, dotted, defining);
      if (!preview.isReadable()) {
        notes.add(
            new PointcutPreviewResult.ClassNote(
                dotted,
                PointcutPreviewResult.ClassNote.Status.UNREADABLE,
                "the class file could not be read from this loader chain; the answer is unknown,"
                    + " not \"no match\""));
        continue;
      }
      List<MethodWeaver.Plan> plans = preview.plans();
      if (plans.isEmpty()) {
        // The planner emits nothing in two different situations, and an operator must be able to
        // tell them apart: the expression does not select this class at all, or it selects the
        // class but nothing here is decidable from a class file (a signature matcher is settled
        // once the type is loaded). "No match" for the second would read as a broken hook.
        boolean selectedFromHeader =
            preview.definitionNames() != null
                && preview.definitionNames().contains(PREVIEW_DEFINITION_NAME);
        if (selectedFromHeader) {
          notes.add(
              new PointcutPreviewResult.ClassNote(
                  dotted,
                  PointcutPreviewResult.ClassNote.Status.UNDECIDABLE,
                  "the expression selects this class from its class file, but no matching method"
                      + " can be decided from the file alone (a signature matcher, or every"
                      + " method is one the engine refuses); the class is planned again once it"
                      + " is loaded"));
        } else {
          notes.add(
              new PointcutPreviewResult.ClassNote(
                  dotted,
                  PointcutPreviewResult.ClassNote.Status.NO_MATCH,
                  "the expression does not select this class"));
        }
        continue;
      }
      noteIfLiveDefinitionsAlsoSelect(registry, dotted, defining, notes);
      boolean wildcard = false;
      for (int p = 0; p < plans.size(); p++) {
        MethodWeaver.Plan plan = plans.get(p);
        boolean planWildcard = plan.methodName() == null;
        wildcard |= planWildcard;
        methods.add(
            new PointcutPreviewResult.MethodMatch(
                dotted, plan.methodName(), plan.methodDescriptor(), plan.mode().name(), planWildcard));
      }
      if (wildcard) {
        notes.add(
            new PointcutPreviewResult.ClassNote(
                dotted,
                PointcutPreviewResult.ClassNote.Status.UNDECIDABLE,
                "the engine emits a class-wide plan here; which methods fire is settled at call"
                    + " time"));
      }
    }

    List<PointcutPreviewResult.ClassNote> expressionNotes =
        describeExpressionLimits(parsed, methods.isEmpty() ? candidates : null);
    for (int i = 0; i < expressionNotes.size(); i++) {
      PointcutPreviewResult.ClassNote note = expressionNotes.get(i);
      notes.add(note);
      if (note.status() == PointcutPreviewResult.ClassNote.Status.UNDECIDABLE) {
        undecidable = true;
      }
    }
    runtimeOnly = containsRuntimeCondition(parsed);
    return new PointcutPreviewResult(
        expression, null, methods, notes, runtimeOnly || undecidable);
  }

  /**
   * Notes when the live registry holds a definition, other than the preview's own, that also selects
   * this class.
   *
   * <p>The plan set reported is the preview expression's alone (the throwaway registry holds nothing
   * else), but a class where a live hook is also active is not quiet in production: an operator
   * reading "this expression weaves two methods" must not conclude the other hooks are absent. The
   * live registry answers this from the class file header, so no type is loaded and no plugin's
   * initialize() runs.
   */
  private static void noteIfLiveDefinitionsAlsoSelect(
      InterceptorRegistry registry,
      String dotted,
      ClassLoader loader,
      List<PointcutPreviewResult.ClassNote> notes) {
    if (registry == null) {
      return;
    }
    List<InterceptorDefinition> selecting =
        SelfWeavePlanner.liveDefinitionsFor(registry, dotted, null, loader);
    if (selecting.isEmpty()) {
      return;
    }
    List<String> names = new ArrayList<>(selecting.size());
    for (int i = 0; i < selecting.size(); i++) {
      names.add(selecting.get(i).getName());
    }
    notes.add(
        new PointcutPreviewResult.ClassNote(
            dotted,
            PointcutPreviewResult.ClassNote.Status.UNDECIDABLE,
            "other registered definitions also select this class: " + names
                + " (the preview expression is " + PREVIEW_DEFINITION_NAME + ")"));
  }

  /**
   * The expression-level limits: a class-level annotation or a per-call condition that no class
   * file can decide.
   *
   * <p>The per-call conditions are the same designator set the planner treats as runtime-only, so
   * the preview's {@code runtimeOnly} flag agrees with the engine's own notion. The class-level
   * annotations ({@code @within}/{@code @target}/{@code @this}) are the ones the registry can only
   * answer from a loaded type: the answer stays partial, and saying so is the difference between
   * "you will see this fire" and "the hook is broken".
   */
  private static List<PointcutPreviewResult.ClassNote> describeExpressionLimits(
      PointcutExpression expression, List<String> classesWhenNoMethodMatched) {
    List<PointcutPreviewResult.ClassNote> notes = new ArrayList<>();
    boolean classAnnotation = false;
    for (PointcutExpression operand : flatten(expression)) {
      PointcutExpression.Type type = operand.getType();
      if (type == PointcutExpression.Type.AT_WITHIN
          || type == PointcutExpression.Type.AT_TARGET
          || type == PointcutExpression.Type.AT_THIS) {
        classAnnotation = true;
      }
    }
    if (classAnnotation) {
      notes.add(
          new PointcutPreviewResult.ClassNote(
              null,
              PointcutPreviewResult.ClassNote.Status.UNDECIDABLE,
              "@within/@target/@this select by a class-level annotation, which needs the loaded"
                  + " type; the matching set may be wider than this preview"));
    }
    if (containsRuntimeCondition(expression)) {
      notes.add(
          new PointcutPreviewResult.ClassNote(
              null,
              PointcutPreviewResult.ClassNote.Status.UNDECIDABLE,
              "the selection includes a condition evaluated per call (args/target/this/@args/"
                  + "if/cflow/withincode); the woven set is the widest dispatch can reach"));
    }
    if (classesWhenNoMethodMatched == null) {
      return notes;
    }
    // Nothing matched at all. Walk the expression for a designator the class file cannot decide
    // before letting the caller read "no match" as "this hook is broken".
    for (PointcutExpression operand : flatten(expression)) {
      if (operand.getType() == PointcutExpression.Type.AT_ANNOTATION) {
        notes.add(
            new PointcutPreviewResult.ClassNote(
                classesWhenNoMethodMatched.get(0),
                PointcutPreviewResult.ClassNote.Status.UNDECIDABLE,
                "@annotation is decided from the method table only when the class file carries the"
                    + " annotation; a method whose annotation is CLASS-retained is invisible here"));
        break;
      }
    }
    return notes;
  }

  /** Whether any operand of the expression (in any conjunction) is a per-call condition. */
  private static boolean containsRuntimeCondition(PointcutExpression expression) {
    for (PointcutExpression operand : flatten(expression)) {
      PointcutExpression.Type type = operand.getType();
      if (type == PointcutExpression.Type.ARGS
          || type == PointcutExpression.Type.TARGET
          || type == PointcutExpression.Type.THIS
          || type == PointcutExpression.Type.AT_ARGS
          || type == PointcutExpression.Type.AT_TARGET
          || type == PointcutExpression.Type.AT_THIS
          || type == PointcutExpression.Type.IF
          || type == PointcutExpression.Type.CFLOW
          || type == PointcutExpression.Type.CFLOW_BELOW
          || type == PointcutExpression.Type.WITHIN_CODE) {
        return true;
      }
    }
    return false;
  }

  /** The leaves of an expression tree, in source order. */
  private static List<PointcutExpression> flatten(PointcutExpression expression) {
    List<PointcutExpression> leaves = new ArrayList<>();
    collect(expression, leaves);
    return leaves;
  }

  private static void collect(PointcutExpression expression, List<PointcutExpression> leaves) {
    if (expression == null) {
      return;
    }
    switch (expression.getType()) {
      case AND:
      case OR:
        collect(expression.getLeft(), leaves);
        collect(expression.getRight(), leaves);
        return;
      case NOT:
        collect(expression.getOperand(), leaves);
        return;
      default:
        leaves.add(expression);
    }
  }

  /**
   * A no-op interceptor, so the definition is valid while contributing nothing at dispatch.
   *
   * <p>The preview registers a definition only to feed the engine's class/method matching; no
   * woven bytecode ever exists for it, so its callbacks are unreachable.
   */
  private static final class PreviewInterceptor
      implements com.github.cc11001100.weavergirl.api.interceptor.Interceptor {}
}
