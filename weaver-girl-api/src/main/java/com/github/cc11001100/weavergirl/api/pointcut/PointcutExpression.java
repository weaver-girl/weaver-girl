package com.github.cc11001100.weavergirl.api.pointcut;

import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import java.util.regex.Pattern;

public class PointcutExpression {

  public enum Type {
    EXECUTION,
    AT_ANNOTATION,
    AT_WITHIN,
    WITHIN,
    SUBCLASS_OF,
    IMPLEMENTING,
    AT_ARGS,
    AT_TARGET,
    CALL,
    HANDLER,
    AND,
    OR,
    NOT,
    CFLOW,
    IF,
    /** {@code args(typePattern...)} — matches the runtime argument types (subtypes included). */
    ARGS,
    /** {@code target(typePattern)} — matches the runtime type of the invoked object. */
    TARGET,
    /** {@code this(typePattern)} — matches the runtime type of the proxy (the invoked object here). */
    THIS,
    /** {@code cflowbelow(expr)} — matches only within a matching caller (never the join point itself). */
    CFLOW_BELOW,
    /** {@code withincode(class.method)} — matches join points executed inside that method. */
    WITHIN_CODE,
    /** {@code @this(Ann)} — matches when the receiving object's type is annotated (runtime). */
    AT_THIS,
    /** {@code get(field)} — matches a field read (used with a FieldInterceptor). */
    GET_FIELD,
    /** {@code set(field)} — matches a field write (used with a FieldInterceptor). */
    SET_FIELD,
    /** {@code bean(namePattern)} — Spring's by-bean-name designator; here by class name. */
    BEAN
  }

  /**
   * Whether any {@code cflow()} expression has ever been built in this JVM.
   *
   * <p>An inlined advice pushes a frame on every woven method so a {@code cflow()} evaluated deeper
   * in the call stack can inspect its callers. When no cflow expression exists, nothing will ever
   * read that stack, so the push can be skipped entirely — it costs a string concatenation and
   * ThreadLocal work on every intercepted call. The flag is monotonic: once a cflow expression
   * exists, tracking stays on for the life of the process.
   */
  private static volatile boolean cflowTrackingRequired = false;

  private final Type type;
  private final String returnType;
  private final String classPattern;
  private final String methodPattern;
  private final String paramPattern;
  private final String annotationClassName;
  private final String packageName;
  private final String className;
  private final String interfaceName;
  private final PointcutExpression left;
  private final PointcutExpression right;
  private final String argumentAnnotationClassName;
  private final int[] argumentIndexes;
  private final String targetAnnotationClassName;
  private final String callReturnType;
  private final String callClassPattern;
  private final String callMethodPattern;
  private final String callParamPattern;
  private final String handlerExceptionType;
  private final PointcutExpression cflowExpression;
  private final String ifCondition;

  private PointcutExpression(
      Type type,
      String returnType,
      String classPattern,
      String methodPattern,
      String paramPattern,
      String annotationClassName,
      String packageName,
      String className,
      String interfaceName,
      PointcutExpression left,
      PointcutExpression right,
      String argumentAnnotationClassName,
      int[] argumentIndexes,
      String targetAnnotationClassName,
      String callReturnType,
      String callClassPattern,
      String callMethodPattern,
      String callParamPattern,
      String handlerExceptionType,
      PointcutExpression cflowExpression,
      String ifCondition) {
    this.type = type;
    this.returnType = returnType;
    this.classPattern = classPattern;
    this.methodPattern = methodPattern;
    this.paramPattern = paramPattern;
    this.annotationClassName = annotationClassName;
    this.packageName = packageName;
    this.className = className;
    this.interfaceName = interfaceName;
    this.left = left;
    this.right = right;
    this.argumentAnnotationClassName = argumentAnnotationClassName;
    this.argumentIndexes = argumentIndexes;
    this.targetAnnotationClassName = targetAnnotationClassName;
    this.callReturnType = callReturnType;
    this.callClassPattern = callClassPattern;
    this.callMethodPattern = callMethodPattern;
    this.callParamPattern = callParamPattern;
    this.handlerExceptionType = handlerExceptionType;
    this.cflowExpression = cflowExpression;
    this.ifCondition = ifCondition;
    // Every expression that reads the cflow stack must turn the stack on: cflow(), cflowbelow() and
    // withincode() all evaluate against it. Only CFLOW used to set this, so a pointcut that used
    // cflowbelow(...) or withincode(...) on its own never pushed a frame and could never match.
    if (type == Type.CFLOW || type == Type.CFLOW_BELOW || type == Type.WITHIN_CODE) {
      cflowTrackingRequired = true;
    }
  }

  /**
   * Whether the woven advice must maintain the cflow call stack.
   *
   * <p>False until a {@code cflow()} expression is constructed; reading it is a single volatile
   * read, cheap enough for the per-invocation path.
   *
   * @return true when some cflow expression exists and call-stack tracking is needed
   * @since 1.0.0
   */
  public static boolean isCflowTrackingRequired() {
    return cflowTrackingRequired;
  }

  public static PointcutExpression execution(
      String returnType, String classPattern, String methodPattern, String paramPattern) {
    return new PointcutExpression(
        Type.EXECUTION,
        returnType,
        classPattern,
        methodPattern,
        paramPattern,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  public static PointcutExpression atAnnotation(String annotationClassName) {
    return new PointcutExpression(
        Type.AT_ANNOTATION,
        null,
        null,
        null,
        null,
        annotationClassName,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  public static PointcutExpression atWithin(String annotationClassName) {
    return new PointcutExpression(
        Type.AT_WITHIN,
        null,
        null,
        null,
        null,
        annotationClassName,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  public static PointcutExpression within(String packageName) {
    return new PointcutExpression(
        Type.WITHIN,
        null,
        null,
        null,
        null,
        null,
        packageName,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  public static PointcutExpression subclassOf(String className) {
    return new PointcutExpression(
        Type.SUBCLASS_OF,
        null,
        null,
        null,
        null,
        null,
        null,
        className,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  public static PointcutExpression implementing(String interfaceName) {
    return new PointcutExpression(
        Type.IMPLEMENTING,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        interfaceName,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  public static PointcutExpression atArgs(String annotationClassName, int... argumentIndexes) {
    return new PointcutExpression(
        Type.AT_ARGS,
        null,
        null,
        null,
        null,
        annotationClassName,
        null,
        null,
        null,
        null,
        null,
        annotationClassName,
        argumentIndexes,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  /**
   * {@code args(typePattern[, ...])} — matches when the runtime argument types match the pattern.
   *
   * <p>Unlike a signature match, this is evaluated at call time against the actual argument objects,
   * so a subtype (or a supertype pattern) matches as AspectJ does: {@code args(java.lang.CharSequence)}
   * matches a call whose argument is a {@code StringBuilder}. A leading/following {@code ..} at the
   * argument level (e.g. {@code args(.., java.lang.String)}) is honoured.
   *
   * @param typePattern comma-separated type patterns; {@code ..} matches any number of arguments
   * @return the expression
   */
  public static PointcutExpression argsTypes(String typePattern) {
    return new PointcutExpression(
        Type.ARGS, null, null, null, typePattern, null, null, null, null, null, null, null, null,
        null, null, null, null, null, null, null, null);
  }

  /**
   * {@code target(typePattern)} — matches when the invoked object's runtime type matches.
   *
   * @param typePattern a fully-qualified type name, or {@code *} to match any object
   * @return the expression
   */
  public static PointcutExpression targetType(String typePattern) {
    return new PointcutExpression(
        Type.TARGET, null, null, null, null, null, null, typePattern, null, null, null, null, null,
        null, null, null, null, null, null, null, null);
  }

  /**
   * {@code this(typePattern)} — matches when the runtime type of the receiving object matches. In a
   * hook base there is no separate proxy object, so this is evaluated the same way as {@code
   * target(typePattern)}.
   *
   * @param typePattern a fully-qualified type name, or {@code *} to match any object
   * @return the expression
   */
  public static PointcutExpression thisType(String typePattern) {
    return new PointcutExpression(
        Type.THIS, null, null, null, null, null, null, typePattern, null, null, null, null, null,
        null, null, null, null, null, null, null, null);
  }

  public static PointcutExpression atTarget(String annotationClassName) {
    return new PointcutExpression(
        Type.AT_TARGET,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        annotationClassName,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  /**
   * {@code @this(annotationClassName)} — matches when the runtime receiving object's type carries
   * the annotation. In this framework there is no separate proxy, so this is evaluated like
   * {@code @target};
   *
   * @param annotationClassName the annotation type's fully-qualified name
   * @return the expression
   */
  public static PointcutExpression atThis(String annotationClassName) {
    return new PointcutExpression(
        Type.AT_THIS,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        annotationClassName,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }
  /**
   * {@code get(field)} — a field read (route through a FieldInterceptor).
   *
   * @param fieldName the field name
   * @return the expression
   */
  public static PointcutExpression getField(String fieldName) {
    return new PointcutExpression(
        Type.GET_FIELD, null, null, fieldName, null, null, null, null, null, null, null,
        null, null, null, null, null, null, null, null, null, null);
  }

  /**
   * {@code set(field)} — a field write (route through a FieldInterceptor).
   *
   * @param fieldName the field name
   * @return the expression
   */
  public static PointcutExpression setField(String fieldName) {
    return new PointcutExpression(
        Type.SET_FIELD, null, null, fieldName, null, null, null, null, null, null, null,
        null, null, null, null, null, null, null, null, null, null);
  }

  /**
   * {@code bean(namePattern)} — Spring's by-bean-name designator. This framework has no Spring bean
   * container, so it matches by <em>class name</em> instead: {@code bean(*Service)} matches any class
   * whose name ends in "Service". That is the closest honest equivalent; a bean name that is not the
   * class's own name cannot be resolved without the container.
   *
   * @param namePattern a class-name pattern (Spring-style {@code *} wildcard)
   * @return the expression
   */
  public static PointcutExpression bean(String fieldName) {
    return new PointcutExpression(
        Type.BEAN, null, null, fieldName, null, null, null, null, null, null, null,
        null, null, null, null, null, null, null, null, null, null);
  }


  public static PointcutExpression and(PointcutExpression left, PointcutExpression right) {
    return new PointcutExpression(
        Type.AND,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        left,
        right,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  public static PointcutExpression or(PointcutExpression left, PointcutExpression right) {
    return new PointcutExpression(
        Type.OR,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        left,
        right,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  public static PointcutExpression not(PointcutExpression expr) {
    return new PointcutExpression(
        Type.NOT,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        expr,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  /**
   * Creates a {@code call(...)} pointcut expression.
   *
   * <p><b>Semantics note (honest description):</b> this DSL keyword is currently an alias for
   * {@link #execution(String, String, String, String)}. In AspectJ, {@code call()} matches the
   * <i>call site</i> (the caller's invocation instruction) while {@code execution()} matches the
   * <i>callee's method body</i>. This framework weaves through {@code AgentBuilder} class/method
   * matchers, which operate on the method that is being executed — there is no call-site
   * interception, so {@code call(...)} is rewritten into the same execution-side matcher as
   * {@code execution(...)}.
   *
   * <p>Only {@code classPattern} and {@code methodPattern} participate in matching; {@code
   * returnType} and {@code paramPattern} are retained for display fidelity ({@link #toString()})
   * but are not validated against the target method.
   *
   * @param returnType the declared return type (retained for display only)
   * @param classPattern the class name pattern of the callee
   * @param methodPattern the method name pattern
   * @param paramPattern the parameter signature (retained for display only)
   * @return a CALL pointcut expression
   * @since 1.0.0
   */
  public static PointcutExpression call(
      String returnType, String classPattern, String methodPattern, String paramPattern) {
    return new PointcutExpression(
        Type.CALL,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        returnType,
        classPattern,
        methodPattern,
        paramPattern,
        null,
        null,
        null);
  }

  /**
   * Creates a {@code handler(...)} pointcut expression.
   *
   * <p>{@code handler(exceptionType)} matches exception-handler join points: a method that exits
   * by throwing {@code exceptionType} (or one of its subclasses). Since 2026-12-12 it is
   * <b>live</b> on the YAML/expression path — {@code YamlConfigLoader} turns it into a
   * {@code AdviceMode.CATCH} definition whose {@code CatchPointcut} carries the exception type, so
   * the configured advice receives the caught exception. It matches any class and method
   * statically; the exception type is the selectivity and is checked at dispatch.
   *
   * <p>The engine weaves the enclosing method and dispatches at its <em>exception exit</em> (the
   * JVM offers no per-catch-block hook), so a throw the method catches internally is not reported
   * here — that is the same limitation documented on {@code CatchInterceptor}. For a true
   * instruction-level handler entry use the {@code CATCH} instruction probe.
   *
   * @param exceptionType the fully-qualified exception type to match
   * @return a HANDLER pointcut expression
   * @since 1.0.0
   */
  public static PointcutExpression handler(String exceptionType) {
    return new PointcutExpression(
        Type.HANDLER,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        exceptionType,
        null,
        null);
  }

  public static PointcutExpression cflow(PointcutExpression expression) {
    return new PointcutExpression(
        Type.CFLOW,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        expression,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        expression,
        null);
  }

  /**
   * {@code cflowbelow(expr)} — matches join points executed within the control flow of a matching
   * caller, excluding the matching join point itself. This is AspectJ's strict form; the framework's
   * cflow() evaluates the same caller check (also excluding the join point itself), so both parse and
   * behave alike here rather than differing.
   *
   * @param inner the control-flow pointcut
   * @return the expression
   */
  public static PointcutExpression cflowBelow(PointcutExpression expression) {
    return new PointcutExpression(
        Type.CFLOW_BELOW,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        expression,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        expression,
        null);
  }

  /**
   * {@code withincode(class.method)} — matches a join point executed inside the given method (that
   * method is on the current call stack, including the join point's own frame).
   *
   * @param inner an expression matching the enclosing method, e.g. {@code execution(* Class.method(..))}
   * @return the expression
   */
  public static PointcutExpression withincode(PointcutExpression expression) {
    return new PointcutExpression(
        Type.WITHIN_CODE,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        expression,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        expression,
        null);
  }

  public static PointcutExpression ifCondition(String condition) {
    return new PointcutExpression(
        Type.IF,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        condition);
  }

  public Type getType() {
    return type;
  }

  public String getReturnType() {
    return returnType;
  }

  public String getClassPattern() {
    return classPattern;
  }

  public String getMethodPattern() {
    return methodPattern;
  }

  public String getParamPattern() {
    return paramPattern;
  }

  public String getAnnotationClassName() {
    return annotationClassName;
  }

  public String getPackageName() {
    return packageName;
  }

  public String getClassName() {
    return className;
  }

  public String getInterfaceName() {
    return interfaceName;
  }

  public PointcutExpression getLeft() {
    return left;
  }

  public PointcutExpression getRight() {
    return right;
  }

  public PointcutExpression getOperand() {
    return left;
  }

  public String getArgumentAnnotationClassName() {
    return argumentAnnotationClassName;
  }

  public int[] getArgumentIndexes() {
    return argumentIndexes;
  }

  public String getTargetAnnotationClassName() {
    return targetAnnotationClassName;
  }

  public String getCallReturnType() {
    return callReturnType;
  }

  public String getCallClassPattern() {
    return callClassPattern;
  }

  public String getCallMethodPattern() {
    return callMethodPattern;
  }

  public String getCallParamPattern() {
    return callParamPattern;
  }

  public String getHandlerExceptionType() {
    return handlerExceptionType;
  }

  public PointcutExpression getCflowExpression() {
    return cflowExpression;
  }

  public String getIfCondition() {
    return ifCondition;
  }

  /**
   * Evaluate whether this pointcut's runtime conditions match the current invocation context.
   *
   * <p>This is used for {@link Type#CFLOW} and {@link Type#IF} expressions, which cannot be
   * evaluated purely from static class/method matchers.
   *
   * @param className the current class name
   * @param methodName the current method name
   * @param arguments the method arguments
   * @param returnValue the return value (may be null)
   * @param throwable the thrown exception (may be null)
   * @return true if the runtime condition matches
   * @since 1.0.0
   */
  /** As {@link #evaluateRuntimeCondition(String, String, Object[], Object, Throwable)} without a
   * runtime target; {@code args()/target()/this()} cannot evaluate and are treated as matching only
   * when it is safe to (see the target-aware overload). */
  public boolean evaluateRuntimeCondition(
      String className,
      String methodName,
      Object[] arguments,
      Object returnValue,
      Throwable throwable) {
    return evaluateRuntimeCondition(className, methodName, arguments, returnValue, throwable, null);
  }

  /**
   * Evaluate the runtime part of a pointcut against the call, including the invoked object for
   * {@code args()/target()/this()}.
   *
   * @param target the invoked object, or null when it is not available (a null target makes
   *     {@code target()/this()} not match and {@code args()} evaluate the argument types only)
   */
  public boolean evaluateRuntimeCondition(
      String className,
      String methodName,
      Object[] arguments,
      Object returnValue,
      Throwable throwable,
      Object target) {
    switch (type) {
      case CFLOW:
      case CFLOW_BELOW:
        return evaluateCflow(className, methodName);
      case WITHIN_CODE:
        return evaluateWithinCode(className, methodName);
      case IF:
        return evaluateIf(arguments, returnValue, throwable);
      case ARGS:
        return matchesArgTypes(paramPattern, arguments);
      case TARGET:
      case THIS:
        return matchesRuntimeType(this.className, target);
      case AND:
        return left.evaluateRuntimeCondition(className, methodName, arguments, returnValue, throwable, target)
            && right.evaluateRuntimeCondition(className, methodName, arguments, returnValue, throwable, target);
      case OR:
        return left.evaluateRuntimeCondition(className, methodName, arguments, returnValue, throwable, target)
            || right.evaluateRuntimeCondition(className, methodName, arguments, returnValue, throwable, target);
      case NOT:
        return !left.evaluateRuntimeCondition(className, methodName, arguments, returnValue, throwable, target);
      case AT_ARGS:
        return matchesArgAnnotation(argumentAnnotationClassName, argumentIndexes, arguments);
      default:
        // For static matchers (execution, @annotation, etc.), always match
        return true;
    }
  }

  /**
   * Spring {@code @args(Ann, i...)} matches when the runtime argument at a given index has a type
   * annotated with {@code Ann}. This is the runtime form (the real argument object's class, so a
   * dynamic subtype is included); it is why {@code AT_ARGS} to a Pointcut is an always-matching
   * static matcher decided here, not a compile-time parameter-type check.
   */
  private boolean matchesArgAnnotation(String annotationName, int[] indexes, Object[] arguments) {
    Object[] actual = arguments == null ? new Object[0] : arguments;
    // No explicit index means every argument position is considered.
    int[] wanted = indexes != null && indexes.length > 0 ? indexes : indicesOf(actual);
    for (int index : wanted) {
      if (index < 0 || index >= actual.length) {
        return false;
      }
      Object value = actual[index];
      if (value == null) {
        return false;
      }
      if (!isAnnotatedWith(value.getClass(), annotationName)) {
        return false;
      }
    }
    return wanted.length > 0;
  }

  private static int[] indicesOf(Object[] actual) {
    int[] all = new int[actual.length];
    for (int i = 0; i < actual.length; i++) {
      all[i] = i;
    }
    return all;
  }

  private static boolean isAnnotatedWith(Class<?> type, String annotationName) {
    try {
      Class<?> ann = Class.forName(annotationName, false, type.getClassLoader());
      if (!ann.isAnnotation()) {
        return false;
      }
      return type.isAnnotationPresent((Class<? extends java.lang.annotation.Annotation>) ann);
    } catch (Throwable cannotResolve) {
      return false;
    }
  }

  /**
   * Match the runtime argument types against an {@code args(...)} type pattern. Each comma-separated
   * element is a type name; a leading or trailing {@code ..} matches any number of arguments on that
   * side; {@code *} matches any single argument; a bare type matches when the runtime argument is
   * assignable to it.
   */
  private boolean matchesArgTypes(String typePattern, Object[] arguments) {
    String[] wanted = typePattern == null ? new String[0] : typePattern.split(",", -1);
    for (int i = 0; i < wanted.length; i++) {
      wanted[i] = wanted[i].trim();
    }
    Object[] actual = arguments == null ? new Object[0] : arguments;
    return matchArgSequence(wanted, 0, actual, 0);
  }

  private boolean matchArgSequence(String[] wanted, int wi, Object[] actual, int ai) {
    // A trailing ".." matches the rest.
    if (wi == wanted.length) {
      return ai == actual.length;
    }
    String w = wanted[wi];
    if (w.equals("..")) {
      for (int skip = ai; skip <= actual.length; skip++) {
        if (matchArgSequence(wanted, wi + 1, actual, skip)) {
          return true;
        }
      }
      return false;
    }
    if (ai >= actual.length) {
      return false;
    }
    if (w.equals("*")) {
      return matchArgSequence(wanted, wi + 1, actual, ai + 1);
    }
    Object value = actual[ai];
    if (value == null) {
      // null has no runtime type; a non-"*" pattern needs a type, so it does not match.
      return matchArgSequence(wanted, wi + 1, actual, ai + 1) && false;
    }
    Class<?> wantedType = null;
    try {
      wantedType = resolveArgumentType(w, value);
    } catch (Throwable cannotResolve) {
      // Unknown type: fall back to a name comparison on the argument's class.
      return value.getClass().getName().equals(w)
          && matchArgSequence(wanted, wi + 1, actual, ai + 1);
    }
    if (wantedType == null) {
      return value.getClass().getName().equals(w)
          && matchArgSequence(wanted, wi + 1, actual, ai + 1);
    }
    if (!wantedType.isAssignableFrom(value.getClass())) {
      return false;
    }
    return matchArgSequence(wanted, wi + 1, actual, ai + 1);
  }

  /**
   * Resolves one {@code args()} type name against a runtime argument.
   *
   * <p>Two spellings reach here that {@code Class.forName} cannot resolve: a primitive type name
   * ({@code int}, {@code boolean}, …) — {@code Class.forName} throws for it, yet AspectJ's
   * vocabulary allows it and the runtime value is necessarily boxed, so it maps onto its wrapper —
   * and {@code Class} (binary {@code L…;} form) already being a valid name. The mapped type is
   * also applied to any type whose name is the wrapper's, so {@code args(int)} and
   * {@code args(java.lang.Integer)} decide identically against a boxed argument.
   *
   * @param name the type name from the pattern
   * @param value the runtime argument (non-null)
   * @return the type to test assignability against, or null when no type could be resolved
   */
  private static Class<?> resolveArgumentType(String name, Object value) throws ClassNotFoundException {
    Class<?> primitive = ARGUMENT_PRIMITIVES.get(name);
    if (primitive == null) {
      return Class.forName(name, false, value.getClass().getClassLoader());
    }
    // The boxed argument's own type is the wrapper; when it is the mapped wrapper the match is
    // exact, so no reflection is needed at all on the hot path.
    if (primitive.isInstance(value)) {
      return primitive;
    }
    throw new ClassNotFoundException(name);
  }

  /** Primitive type names to the wrapper class a boxed runtime argument carries. */
  private static final java.util.Map<String, Class<?>> ARGUMENT_PRIMITIVES;

  static {
    java.util.Map<String, Class<?>> map = new java.util.HashMap<>();
    map.put("boolean", Boolean.class);
    map.put("byte", Byte.class);
    map.put("char", Character.class);
    map.put("short", Short.class);
    map.put("int", Integer.class);
    map.put("long", Long.class);
    map.put("float", Float.class);
    map.put("double", Double.class);
    ARGUMENT_PRIMITIVES = java.util.Collections.unmodifiableMap(map);
  }

  /**
   * Match the invoked object's runtime type against a {@code target()}/{@code this()} pattern.
   * {@code *} matches any object; otherwise a type name (or a {@code ..}/{@code *} pattern) matches
   * when the object's class is assignable to it, or (for a pattern with wildcards) when its name
   * matches. A null target cannot match a concrete type.
   */
  private boolean matchesRuntimeType(String typePattern, Object target) {
    String pattern = typePattern == null ? "" : typePattern.trim();
    // No invoked object means the condition cannot hold: target()/this() describe the object.
    if (target == null) {
      return false;
    }
    if (pattern.isEmpty() || pattern.equals("*")) {
      return true;
    }
    if (containsWildcard(pattern)) {
      return Pattern.compile(convertToRegex(pattern)).matcher(target.getClass().getName()).matches();
    }
    try {
      Class<?> wantedType = Class.forName(pattern, false, target.getClass().getClassLoader());
      return wantedType.isAssignableFrom(target.getClass());
    } catch (Throwable cannotResolve) {
      return target.getClass().getName().equals(pattern);
    }
  }

  private boolean evaluateCflow(String className, String methodName) {
    PointcutExpression inner = cflowExpression;
    if (inner == null) {
      return true;
    }
    // Check if the inner pointcut matches any frame in the current call stack,
    // excluding the topmost frame (the current method being evaluated).
    // This implements AspectJ-compatible cflow semantics: cflow(expr) matches
    // join points that are executed WITHIN the control flow of expr, meaning
    // expr matches some CALLER of the current join point, not the join point itself.
    CflowContext ctx = CflowContext.current();
    if (ctx == null) {
      return false;
    }
    return ctx.matchesExcludingTop(inner, className, methodName);
  }

  private boolean evaluateWithinCode(String className, String methodName) {
    PointcutExpression inner = cflowExpression;
    if (inner == null) {
      return true;
    }
    CflowContext ctx = CflowContext.current();
    if (ctx == null) {
      return false;
    }
    return ctx.matches(inner, className, methodName);
  }

  /**
   * Whether a runtime condition is evaluated by {@link #evaluateIf} at every call.
   *
   * <p>An unknown condition is reported by the registration path and answered {@code false} at
   * dispatch. This method is the one the registration path asks, so both agree by construction:
   * a condition this returns {@code true} for is never rejected, and one it returns {@code false}
   * for is never silently widened.
   *
   * @param condition the condition, possibly null or blank
   * @return true when the condition is null/blank (no filter) or one of the supported forms
   */
  public static boolean isIfConditionSupported(String condition) {
    return parseIfCondition(condition) != null;
  }

  private static boolean isInteger(String text) {
    if (text.isEmpty()) {
      return false;
    }
    try {
      Integer.parseInt(text.trim());
      return true;
    } catch (NumberFormatException notANumber) {
      return false;
    }
  }

  /**
   * Parses one {@code if()} condition into the small form the dispatch path evaluates.
   *
   * <p>One parse, two callers: {@link #isIfConditionSupported} answers "was it parsed", and {@link
   * #evaluateIf} switches on the parsed form. Keeping them on the same parser is what stops the
   * registration-time check from accepting a spelling dispatch does not understand — the failure
   * mode this whole change exists to close.
   *
   * @param condition the condition, possibly null or blank
   * @return the parsed form, or null when the spelling is not one the evaluator answers
   */
  private static IfCondition parseIfCondition(String condition) {
    if (condition == null || condition.trim().isEmpty()) {
      return IfCondition.NONE;
    }
    String trimmed = condition.trim();
    // "args.length >3" (no space) is not one of the forms evaluateIf answers, so accepting it here
    // would make the two disagree: the registration path would stay quiet and dispatch would
    // answer false. The space is part of the syntax, exactly as the help text documents it.
    if (trimmed.startsWith("args.length > ")) {
      return integerOrNull(trimmed.substring("args.length > ".length()), IfConditionKind.ARGS_MORE_THAN);
    }
    if (trimmed.startsWith("args.length >= ")) {
      return integerOrNull(
          trimmed.substring("args.length >= ".length()), IfConditionKind.ARGS_AT_LEAST);
    }
    if ("args != null".equals(trimmed)) {
      return IfCondition.Kind(IfConditionKind.ARGS_NOT_NULL);
    }
    if ("args == null".equals(trimmed)) {
      return IfCondition.Kind(IfConditionKind.ARGS_NULL);
    }
    if (trimmed.startsWith("args[") && trimmed.endsWith("!= null")) {
      int start = trimmed.indexOf('[') + 1;
      int end = trimmed.indexOf(']');
      if (start > 0 && end > start) {
        return integerOrNull(trimmed.substring(start, end), IfConditionKind.ARG_INDEX_NOT_NULL);
      }
      return null;
    }
    // These three are equality tests, not prefixes: "result != null && x" is not a form evaluateIf
    // answers, and accepting the prefix would reject nothing while dispatch answered false.
    if ("result != null".equals(trimmed) || "return != null".equals(trimmed)) {
      return IfCondition.Kind(IfConditionKind.RETURN_NOT_NULL);
    }
    if ("exception != null".equals(trimmed)) {
      return IfCondition.Kind(IfConditionKind.EXCEPTION_NOT_NULL);
    }
    return null;
  }

  private static IfCondition integerOrNull(String text, IfConditionKind kind) {
    if (!isInteger(text)) {
      return null;
    }
    return IfCondition.Operand(kind, Integer.parseInt(text.trim()));
  }

  /** The shapes an {@code if()} condition can take; see {@link #parseIfCondition}. */
  private enum IfConditionKind {
    NONE,
    ARGS_MORE_THAN,
    ARGS_AT_LEAST,
    ARGS_NOT_NULL,
    ARGS_NULL,
    ARG_INDEX_NOT_NULL,
    RETURN_NOT_NULL,
    EXCEPTION_NOT_NULL
  }

  /** A parsed condition: its shape and, for the two counting forms, the threshold/index. */
  private static final class IfCondition {
    static final IfCondition NONE = new IfCondition(IfConditionKind.NONE, 0);

    final IfConditionKind kind;
    final int operand;

    private IfCondition(IfConditionKind kind, int operand) {
      this.kind = kind;
      this.operand = operand;
    }

    static IfCondition Kind(IfConditionKind kind) {
      return new IfCondition(kind, 0);
    }

    static IfCondition Operand(IfConditionKind kind, int operand) {
      return new IfCondition(kind, operand);
    }
  }

  private boolean evaluateIf(Object[] arguments, Object returnValue, Throwable throwable) {
    IfCondition parsed = parseIfCondition(ifCondition);
    if (parsed == null) {
      // A condition the language cannot parse is a typo, not "no filter": answering true would
      // widen the hook to every call of the selected methods, which is the opposite of what the
      // author wrote. It answers false here, and the registration path warns about it.
      return false;
    }
    switch (parsed.kind) {
      case NONE:
        return true;
      case ARGS_MORE_THAN:
        return arguments != null && arguments.length > parsed.operand;
      case ARGS_AT_LEAST:
        return arguments != null && arguments.length >= parsed.operand;
      case ARGS_NOT_NULL:
        return arguments != null;
      case ARGS_NULL:
        return arguments == null;
      case ARG_INDEX_NOT_NULL:
        return arguments != null
            && parsed.operand >= 0
            && parsed.operand < arguments.length
            && arguments[parsed.operand] != null;
      case RETURN_NOT_NULL:
        return returnValue != null;
      case EXCEPTION_NOT_NULL:
        return throwable != null;
      default:
        return false;
    }
  }

  /**
   * ThreadLocal cflow context that tracks matched call stacks for cflow evaluation.
   *
   * <p>This is a minimal implementation that uses a ThreadLocal stack of (className, methodName)
   * pairs. For full AspectJ-compatible cflow, this would need to track the full call stack and
   * support intersection/union of cflow expressions.
   *
   * @since 1.0.0
   */
  public static final class CflowContext {
    private static final ThreadLocal<CflowContext> CURRENT = new ThreadLocal<>();

    /**
     * Class and method names of the frames on this thread, most recent first. Two parallel stacks
     * instead of one of pre-concatenated strings: a push then costs no allocation, and cflow is
     * evaluated on every intercepted call whenever any cflow expression exists.
     */
    private final java.util.Deque<String> classes = new java.util.ArrayDeque<>();

    private final java.util.Deque<String> methods = new java.util.ArrayDeque<>();

    static CflowContext current() {
      return CURRENT.get();
    }

    static void enter(String className, String methodName) {
      CflowContext ctx = CURRENT.get();
      if (ctx == null) {
        ctx = new CflowContext();
        CURRENT.set(ctx);
      }
      ctx.classes.push(className);
      ctx.methods.push(methodName);
    }

    static void exit() {
      CflowContext ctx = CURRENT.get();
      if (ctx != null && !ctx.classes.isEmpty()) {
        ctx.classes.pop();
        ctx.methods.pop();
        if (ctx.classes.isEmpty()) {
          CURRENT.remove();
        }
      }
    }

    /** Whether the most recent frame is the given join point. */
    boolean topIs(String className, String methodName) {
      return !classes.isEmpty()
          && classes.peek().equals(className)
          && methods.peek().equals(methodName);
    }

    boolean matches(PointcutExpression inner, String className, String methodName) {
      // Check if the inner pointcut matches any frame in the call stack
      Pointcut innerPointcut = inner.toPointcut();
      java.util.Iterator<String> classIt = classes.iterator();
      java.util.Iterator<String> methodIt = methods.iterator();
      while (classIt.hasNext() && methodIt.hasNext()) {
        if (innerPointcut.matches(classIt.next(), methodIt.next())) {
          return true;
        }
      }
      return false;
    }

    boolean matchesExcludingTop(PointcutExpression inner, String currentClass, String currentMethod) {
      // AspectJ cflow semantics: the inner pointcut should match some CALLER of the current
      // join point, not the current join point itself.
      // The top of the call stack (most recent frame) is the current method being evaluated,
      // so we skip it and check only the caller frames below it.
      Pointcut innerPointcut = inner.toPointcut();
      java.util.Iterator<String> classIt = classes.iterator();
      java.util.Iterator<String> methodIt = methods.iterator();
      // Skip the first frame (the current method's own frame)
      if (classIt.hasNext()) {
        classIt.next();
        methodIt.next();
      }
      while (classIt.hasNext() && methodIt.hasNext()) {
        if (innerPointcut.matches(classIt.next(), methodIt.next())) {
          return true;
        }
      }
      return false;
    }
  }

  public static boolean enterCflow(String className, String methodName) {
    PointcutExpression.CflowContext ctx = PointcutExpression.CflowContext.current();
    if (ctx == null) {
      ctx = new PointcutExpression.CflowContext();
      PointcutExpression.CflowContext.CURRENT.set(ctx);
    }
    ctx.classes.push(className);
    ctx.methods.push(methodName);
    return true;
  }

  /**
   * Pops the frame for the given join point, if it is the most recent one.
   *
   * <p>The ownership check matters when call-stack tracking is switched on while a call is already
   * in flight: an invocation that entered without pushing must not pop the frame of a caller, or
   * every enclosing cflow evaluation would see a corrupted stack. A frame that does not match is
   * left in place.
   *
   * @param className the class whose frame should be popped
   * @param methodName the method whose frame should be popped
   */
  public static void exitCflow(String className, String methodName) {
    PointcutExpression.CflowContext ctx = PointcutExpression.CflowContext.current();
    if (ctx != null && ctx.topIs(className, methodName)) {
      PointcutExpression.CflowContext.exit();
    }
  }

  /** Drops every cflow frame recorded on this thread. Intended for tests and for a thread that
   * abandoned a request mid-flight. */
  public static void resetCflow() {
    PointcutExpression.CflowContext.CURRENT.remove();
  }

  public Pointcut toPointcut() {
    switch (type) {
      case EXECUTION:
        return new Pointcut(buildClassMatcher(), buildMethodMatcher(), this);
      case AT_ANNOTATION:
        return new Pointcut(
            ClassMatcher.byNamePattern(".*"), MethodMatcher.byAnnotation(annotationClassName), this);
      case AT_WITHIN:
        return new Pointcut(ClassMatcher.byAnnotation(annotationClassName), MethodMatcher.any(), this);
      case WITHIN:
        return new Pointcut(
            ClassMatcher.byNamePattern(convertToRegex(packageName)), MethodMatcher.any(), this);
      case SUBCLASS_OF:
        return new Pointcut(ClassMatcher.bySuperClass(className), MethodMatcher.any(), this);
      case IMPLEMENTING:
        return new Pointcut(ClassMatcher.byInterface(interfaceName), MethodMatcher.any(), this);
      case AT_ARGS:
        // Runtime form (see matchesArgAnnotation): always-matching static matcher, decided at call
        // time against the real argument types.
        return new Pointcut(ClassMatcher.any(), MethodMatcher.any(), this);
      case AT_TARGET:
      case AT_THIS:
        return new Pointcut(
            ClassMatcher.byAnnotation(targetAnnotationClassName), MethodMatcher.any(), this);
      case BEAN:
        // Spring's bean(*Service) matches a name starting with any characters, dots included, so
        // '*' here is "any" (convertToRegex's [^.]* would stop at a package dot and miss a FQN).
        return new Pointcut(
            ClassMatcher.byNamePattern(beanNameRegex(methodPattern)), MethodMatcher.any(), this);
      case GET_FIELD:
        return new Pointcut(ClassMatcher.any(), MethodMatcher.byFieldGet(methodPattern), this);
      case SET_FIELD:
        return new Pointcut(ClassMatcher.any(), MethodMatcher.byFieldSet(methodPattern), this);
      case CALL:
        // call() is an alias for execution() in this framework (see the call() factory javadoc):
        // there is no call-site weaving, so we build the same exact/pattern matchers as
        // execution() from the callee's class and method patterns.
        return new Pointcut(
            buildClassMatcher(callClassPattern), buildMethodMatcher(callMethodPattern), this);
      case HANDLER:
        // A handler join point is any catch of the declared exception type, in any class. The
        // exception type is the selectivity, carried by {@link #getHandlerExceptionType()} and
        // turned into a catch advice definition by the consumer (the definition builder picks
        // AdviceMode.CATCH, and the interceptor's CatchPointcut carries the type). Matching any
        // class/method here is what lets that definition weave the method that throws; the type
        // filter happens at dispatch. (Before 2026-12-12 this matched a method literally named
        // "handler", which silently never matched a real catch block.)
        return new Pointcut(ClassMatcher.any(), MethodMatcher.any(), this);
      case CFLOW:
      case CFLOW_BELOW:
      case WITHIN_CODE:
        // cflow/cflowbelow/withincode are runtime conditions, not static class/method matchers.
        // Return an always-matching pointcut and let the runtime evaluator decide.
        return new Pointcut(ClassMatcher.any(), MethodMatcher.any(), this);
      case IF:
        // if() is a runtime boolean condition, not a static matcher.
        return new Pointcut(ClassMatcher.any(), MethodMatcher.any(), this);
      case ARGS:
      case TARGET:
      case THIS:
        // args()/target()/this() are runtime conditions on argument and target types, not static
        // class/method matchers: the method set is decided by the other side of an AND, and this
        // operand contributes only its runtime check.
        //
        // This operand must match ANY class and ANY method. It used to match any class but no
        // method, so `args(java.lang.String)` on its own selected no method at all, and
        // `execution(* X.m(..)) && args(java.lang.String)` — the ordinary "only calls with this
        // argument shape" spelling — selected nothing, because Pointcut#matches ANDs both
        // operands and the second one's method matcher always answered false. Since
        // matchRuntime is what evaluates the condition (it checks the method matcher first), an
        // always-matching pair here is also what lets a standalone `args(...)` be decided at
        // dispatch, which is how a runtime-only rule is supposed to work.
        return new Pointcut(ClassMatcher.any(), MethodMatcher.any(), this);
      case AND:
        return left.toPointcut().and(right.toPointcut());
      case OR:
        return left.toPointcut().or(right.toPointcut());
      case NOT:
        return left.toPointcut().negate();
      default:
        throw new IllegalStateException("Unknown expression type: " + type);
    }
  }

  public Pointcut toPointcutWithClassScope(ClassMatcher classScope) {
    switch (type) {
      case EXECUTION:
        return new Pointcut(buildClassMatcher(), buildMethodMatcher(), this);
      case AT_ANNOTATION:
        return new Pointcut(classScope, MethodMatcher.byAnnotation(annotationClassName), this);
      case AT_WITHIN:
        return new Pointcut(ClassMatcher.byAnnotation(annotationClassName), MethodMatcher.any(), this);
      case WITHIN:
        return new Pointcut(
            ClassMatcher.byNamePattern(convertToRegex(packageName)), MethodMatcher.any(), this);
      case SUBCLASS_OF:
        return new Pointcut(ClassMatcher.bySuperClass(className), MethodMatcher.any(), this);
      case IMPLEMENTING:
        return new Pointcut(ClassMatcher.byInterface(interfaceName), MethodMatcher.any(), this);
      case AT_ARGS:
        // Runtime form (see matchesArgAnnotation): always-matching static matcher, decided at call
        // time against the real argument types.
        return new Pointcut(ClassMatcher.any(), MethodMatcher.any(), this);
      case AT_TARGET:
      case AT_THIS:
        return new Pointcut(
            ClassMatcher.byAnnotation(targetAnnotationClassName), MethodMatcher.any(), this);
      case BEAN:
        // Spring's bean(*Service) matches a name starting with any characters, dots included, so
        // '*' here is "any" (convertToRegex's [^.]* would stop at a package dot and miss a FQN).
        return new Pointcut(
            ClassMatcher.byNamePattern(beanNameRegex(methodPattern)), MethodMatcher.any(), this);
      case GET_FIELD:
        return new Pointcut(ClassMatcher.any(), MethodMatcher.byFieldGet(methodPattern), this);
      case SET_FIELD:
        return new Pointcut(ClassMatcher.any(), MethodMatcher.byFieldSet(methodPattern), this);
      case CALL:
        // call() is an alias for execution() in this framework (see the call() factory javadoc):
        // there is no call-site weaving, so we build the same exact/pattern matchers as
        // execution() from the callee's class and method patterns.
        return new Pointcut(
            buildClassMatcher(callClassPattern), buildMethodMatcher(callMethodPattern), this);
      case HANDLER:
        // A handler join point is any catch of the declared exception type, in any class. The
        // exception type is the selectivity, carried by {@link #getHandlerExceptionType()} and
        // turned into a catch advice definition by the consumer (the definition builder picks
        // AdviceMode.CATCH, and the interceptor's CatchPointcut carries the type). Matching any
        // class/method here is what lets that definition weave the method that throws; the type
        // filter happens at dispatch. (Before 2026-12-12 this matched a method literally named
        // "handler", which silently never matched a real catch block.)
        return new Pointcut(ClassMatcher.any(), MethodMatcher.any(), this);
      case CFLOW:
      case CFLOW_BELOW:
      case WITHIN_CODE:
      case IF:
      case ARGS:
      case TARGET:
      case THIS:
        return new Pointcut(ClassMatcher.any(), MethodMatcher.any(), this);
      case AND:
        return left.toPointcutWithClassScope(classScope)
            .and(right.toPointcutWithClassScope(classScope));
      case OR:
        return left.toPointcutWithClassScope(classScope)
            .or(right.toPointcutWithClassScope(classScope));
      case NOT:
        return left.toPointcutWithClassScope(classScope).negate();
      default:
        throw new IllegalStateException("Unknown expression type: " + type);
    }
  }

  private ClassMatcher buildClassMatcher() {
    return buildClassMatcher(classPattern);
  }

  private ClassMatcher buildClassMatcher(String pattern) {
    if (pattern == null || pattern.isEmpty()) {
      return ClassMatcher.byNamePattern(".*");
    }
    if (containsWildcard(pattern)) {
      return ClassMatcher.byNamePattern(convertToRegex(pattern));
    }
    return ClassMatcher.byName(pattern);
  }

  /**
   * The common {@code java.lang} types a hook author writes by simple name. AspectJ requires
   * fully-qualified parameter types, but {@code execution(* X.m(String))} is far more readable; the
   * transformer matches parameter types by their binary name, so a bare {@code String} would never
   * match {@code java.lang.String}. Expanding these (and only these) keeps the readable spelling
   * working without guessing at arbitrary class names.
   */
  private static final java.util.Map<String, String> JAVA_LANG_SIMPLE_NAMES;

  static {
    java.util.Map<String, String> map = new java.util.HashMap<>();
    for (String simple : new String[] {
      "Object", "String", "Integer", "Long", "Short", "Byte", "Character", "Boolean", "Double",
      "Float", "Number", "Class", "CharSequence", "StringBuilder", "StringBuffer", "Thread",
      "Throwable", "Exception", "RuntimeException", "Error", "Iterable", "Comparable",
      "Appendable", "AutoCloseable"
    }) {
      map.put(simple, "java.lang." + simple);
    }
    JAVA_LANG_SIMPLE_NAMES = java.util.Collections.unmodifiableMap(map);
  }

  /** Expand any bare java.lang simple names in a comma-separated parameter list, leaving others. */
  static String expandJavaLangSimpleNames(String parameterTypes) {
    String[] parts = parameterTypes.split(",");
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < parts.length; i++) {
      if (i > 0) {
        sb.append(',');
      }
      String trimmed = parts[i].trim();
      sb.append(JAVA_LANG_SIMPLE_NAMES.getOrDefault(trimmed, trimmed));
    }
    return sb.toString();
  }

  private MethodMatcher buildMethodMatcher() {
    // execution(ret Class.method(params)): the parameter signature is part of the selector. ".."
    // (or empty) means any parameters; a concrete list must narrow to that signature, or a
    // process(int) expression would also weave a process(String) overload.
    if (paramPattern != null && !paramPattern.trim().isEmpty() && !paramPattern.trim().equals("..")) {
      String methodName = methodPattern == null ? "" : methodPattern;
      if (!containsWildcard(methodName)) {
        return MethodMatcher.bySignature(methodName, expandJavaLangSimpleNames(paramPattern.trim()));
      }
    }
    return buildMethodMatcher(methodPattern);
  }

  private MethodMatcher buildMethodMatcher(String pattern) {
    if (pattern == null || pattern.isEmpty()) {
      return MethodMatcher.any();
    }
    if (containsWildcard(pattern)) {
      return MethodMatcher.byNamePattern(convertToRegex(pattern));
    }
    return MethodMatcher.byName(pattern);
  }

  /** Bean-name pattern to regex: '*' matches any characters (including ' . '), like Spring. */
  static String beanNameRegex(String pattern) {
    if (pattern == null || pattern.isEmpty()) {
      return ".*";
    }
    StringBuilder sb = new StringBuilder();
    String[] parts = pattern.split("\\*", -1);
    for (int i = 0; i < parts.length; i++) {
      if (i > 0) {
        sb.append(".*");
      }
      if (!parts[i].isEmpty()) {
        sb.append(Pattern.quote(parts[i]));
      }
    }
    return sb.toString();
  }

  static String convertToRegex(String pattern) {
    if (pattern == null || pattern.isEmpty()) {
      return ".*";
    }
    String regex = pattern;
    regex = regex.replace("\\", "\\\\");
    regex = regex.replace("[", "\\[");
    regex = regex.replace("]", "\\]");
    regex = regex.replace("(", "\\(");
    regex = regex.replace(")", "\\)");
    regex = regex.replace("{", "\\{");
    regex = regex.replace("}", "\\}");
    regex = regex.replace("+", "\\+");
    regex = regex.replace("?", "\\?");
    regex = regex.replace("^", "\\^");
    regex = regex.replace("$", "\\$");
    regex = regex.replace("|", "\\|");
    regex = regex.replace("..", "PLACEHOLDER_DOUBLE_DOT");
    regex = regex.replace("*", "[^.]*");
    regex = regex.replace("PLACEHOLDER_DOUBLE_DOT", ".*");
    return regex;
  }

  private static boolean containsWildcard(String pattern) {
    return pattern.contains("*") || pattern.contains("..");
  }

  @Override
  public String toString() {
    switch (type) {
      case EXECUTION:
        return "execution("
            + returnType
            + " "
            + classPattern
            + "."
            + methodPattern
            + "("
            + paramPattern
            + "))";
      case AT_ANNOTATION:
        return "@annotation(" + annotationClassName + ")";
      case AT_WITHIN:
        return "@within(" + annotationClassName + ")";
      case WITHIN:
        return "within(" + packageName + ")";
      case SUBCLASS_OF:
        return "subclassOf(" + className + ")";
      case IMPLEMENTING:
        return "implementing(" + interfaceName + ")";
      case AT_ARGS:
        return "@args("
            + argumentAnnotationClassName
            + ", "
            + java.util.Arrays.toString(argumentIndexes)
            + ")";
      case AT_TARGET:
        return "@target(" + targetAnnotationClassName + ")";
      case BEAN:
        return "bean(" + methodPattern + ")";
      case CALL:
        return "call("
            + (callReturnType != null ? callReturnType + " " : "")
            + callClassPattern
            + "."
            + callMethodPattern
            + "("
            + (callParamPattern != null ? callParamPattern : "..")
            + "))";
      case HANDLER:
        return "handler(" + handlerExceptionType + ")";
      case AND:
        return "(" + left + " && " + right + ")";
      case OR:
        return "(" + left + " || " + right + ")";
      case NOT:
        return "!(" + left + ")";
      default:
        return "PointcutExpression{type=" + type + "}";
    }
  }
}
