package com.github.cc11001100.weavergirl.api.pointcut;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * What a pointcut <em>would</em> weave, answered without loading the classes it names.
 *
 * <p>A pointcut that silently selects nothing is the hardest failure to diagnose in a hook base:
 * the definition is registered, no log line says anything, and the application keeps running with
 * no advice. Until this result existed, the only way to ask "does this expression select this
 * class?" was to let the class load and watch, or to re-implement the engine's matching rules in a
 * separate tool — which drifts from the engine the moment either side changes.
 *
 * <p>This is that answer, produced by the engine's own plan computation
 * ({@code com.github.cc11001100.weavergirl.core.transformer.SelfWeavePlanner}) over class files
 * read without being defined. Nothing here is a second matcher.
 *
 * <p>Three limits are part of the answer, not hidden in it:
 *
 * <ul>
 *   <li>a matcher that needs the loaded type (a class-level annotation, a runtime type check) is
 *       reported as undecidable, never as "no match";
 *   <li>a condition evaluated per call ({@code args}/{@code target}/{@code this}/{@code if}/
 *       {@code cflow}) narrows the set after the weave, so {@link #isRuntimeOnly()} says the result
 *       is the widest set dispatch can reach;
 *   <li>the bytecode itself still gates the weave (generated proxies, the process entry point),
 *       and those gates are applied here the same way the wildcard plan applies them.
 * </ul>
 *
 * @since 1.2.0
 */
public final class PointcutPreviewResult {

  /** One method the engine would emit a plan for. */
  public static final class MethodMatch {
    private final String className;
    private final String method;
    private final String descriptor;
    private final String mode;
    private final boolean wildcard;

    /**
     * @param className the dotted class name
     * @param method the method name, or null for a class-wide wildcard plan
     * @param descriptor the JVM descriptor, or null for a wildcard plan
     * @param mode the weaving protocol the engine assigns ({@code CARRY}, {@code CATCH}, …)
     * @param wildcard true when the plan stands for "every method that fits", not one method
     */
    public MethodMatch(
        String className, String method, String descriptor, String mode, boolean wildcard) {
      this.className = className;
      this.method = method;
      this.descriptor = descriptor;
      this.mode = mode;
      this.wildcard = wildcard;
    }

    /** The dotted class name. */
    public String className() {
      return className;
    }

    /** The method name, or null for a wildcard plan. */
    public String method() {
      return method;
    }

    /** The method's JVM descriptor, or null for a wildcard plan. */
    public String descriptor() {
      return descriptor;
    }

    /** The weaving protocol the engine would emit. */
    public String mode() {
      return mode;
    }

    /** Whether this row stands for every method that fits rather than one named method. */
    public boolean isWildcard() {
      return wildcard;
    }

    @Override
    public String toString() {
      return className + "#" + (method == null ? "*" : method + descriptor) + " [" + mode + "]";
    }
  }

  /** Why one candidate class produced no (or an incomplete) answer. */
  public static final class ClassNote {
    /** The reason categories a note can carry. */
    public enum Status {
      /** The engine never rewrites this class (JDK internals, build/test tooling, agent packages). */
      EXCLUDED,
      /** The class file could not be read from the loader chain; the answer is unknown, not "no". */
      UNREADABLE,
      /** The class file was readable and no registered definition selects it. */
      NO_MATCH,
      /** Part of the selection needs the loaded type or a per-call condition; the answer is partial. */
      UNDECIDABLE
    }

    private final String className;
    private final Status status;
    private final String reason;

    /**
     * @param className the dotted class name, or null for an expression-wide note
     * @param status the reason category
     * @param reason the operator-facing explanation
     */
    public ClassNote(String className, Status status, String reason) {
      this.className = className;
      this.status = status;
      this.reason = reason;
    }

    /** The dotted class name, or null for an expression-wide note. */
    public String className() {
      return className;
    }

    /** The reason category. */
    public Status status() {
      return status;
    }

    /** The operator-facing explanation. */
    public String reason() {
      return reason;
    }

    @Override
    public String toString() {
      return (className == null ? "*" : className) + ": " + status + " (" + reason + ")";
    }
  }

  private final String expression;
  private final String error;
  private final List<MethodMatch> matchedMethods;
  private final List<ClassNote> notes;
  private final boolean runtimeOnly;

  /**
   * @param expression the expression that was previewed
   * @param error the reason no answer was produced, or null for a normal answer
   * @param matchedMethods one row per planned method (a wildcard row where the engine emits a
   *     class-wide plan)
   * @param notes per-class reasons for anything that produced no (or an incomplete) answer
   * @param runtimeOnly whether part of the selection is decided per call
   */
  public PointcutPreviewResult(
      String expression,
      String error,
      List<MethodMatch> matchedMethods,
      List<ClassNote> notes,
      boolean runtimeOnly) {
    this.expression = expression;
    this.error = error;
    this.matchedMethods =
        matchedMethods == null
            ? Collections.<MethodMatch>emptyList()
            : Collections.unmodifiableList(new ArrayList<MethodMatch>(matchedMethods));
    this.notes =
        notes == null
            ? Collections.<ClassNote>emptyList()
            : Collections.unmodifiableList(new ArrayList<ClassNote>(notes));
    this.runtimeOnly = runtimeOnly;
  }

  /**
   * An answer for a context that cannot preview (the default {@code PluginContext} method).
   *
   * @param expression the expression the caller asked about
   * @return a result whose error explains the missing capability
   */
  public static PointcutPreviewResult unsupported(String expression) {
    return new PointcutPreviewResult(
        expression,
        "previewPointcut is not supported by this PluginContext implementation"
            + " (no engine attached)",
        null,
        null,
        false);
  }

  /**
   * A result whose request could not be answered at all (a syntax error, an unknown {@code if()}).
   *
   * @param expression the expression that was rejected
   * @param error the parser's message, verbatim
   * @return a result with the error and no matches
   */
  public static PointcutPreviewResult failed(String expression, String error) {
    return new PointcutPreviewResult(expression, error, null, null, false);
  }

  /** The expression that was previewed. */
  public String expression() {
    return expression;
  }

  /** The reason no answer was produced, or null for a normal answer. */
  public String error() {
    return error;
  }

  /**
   * The classes the engine would weave: the distinct class names among {@link #matchedMethods()}.
   *
   * @return the dotted names, in the order they first appear
   */
  public List<String> matchedClasses() {
    List<String> names = new ArrayList<String>();
    for (MethodMatch match : matchedMethods) {
      if (match.className() != null && !names.contains(match.className())) {
        names.add(match.className());
      }
    }
    return Collections.unmodifiableList(names);
  }

  /** One row per planned method. */
  public List<MethodMatch> matchedMethods() {
    return matchedMethods;
  }

  /** Per-class reasons for anything that produced no (or an incomplete) answer. */
  public List<ClassNote> notes() {
    return notes;
  }

  /**
   * Whether the engine would emit bytecode for at least one method of the given classes.
   *
   * <p>{@code false} means exactly "with the registered definitions and the class files readable
   * from this loader, nothing would be woven" — it is a proof of absence only for the parts the
   * class file decides, so check {@link #isRuntimeOnly()} and the notes before treating it as
   * "this pointcut is broken".
   */
  public boolean wouldWeave() {
    return error == null && !matchedMethods.isEmpty();
  }

  /**
   * Whether part of the selection is evaluated per call, so the woven set is wider than the rows
   * that will actually fire.
   */
  public boolean isRuntimeOnly() {
    return runtimeOnly;
  }

  @Override
  public String toString() {
    if (error != null) {
      return "preview(" + expression + ") failed: " + error;
    }
    return "preview("
        + expression
        + ") wouldWeave="
        + wouldWeave()
        + " methods="
        + matchedMethods
        + " notes="
        + notes;
  }
}
