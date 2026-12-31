package com.github.cc11001100.weavergirl.api.pointcut;

import com.github.cc11001100.weavergirl.api.ValidationUtils;

/**
 * Parses pointcut expression strings into {@link PointcutExpression} instances.
 *
 * <h3>Supported expression forms</h3>
 *
 * <table>
 *   <tr><th>Syntax</th><th>Type</th><th>Example</th></tr>
 *   <tr><td>{@code execution(retType class.method(params))}</td><td>{@link PointcutExpression.Type#EXECUTION}</td>
 *       <td>{@code execution(* com.example.Service.process(..))}</td></tr>
 *   <tr><td>{@code @annotation(className)}</td><td>{@link PointcutExpression.Type#AT_ANNOTATION}</td>
 *       <td>{@code @annotation(com.example.Trace)}</td></tr>
 *   <tr><td>{@code @within(className)}</td><td>{@link PointcutExpression.Type#AT_WITHIN}</td>
 *       <td>{@code @within(com.example.Service)}</td></tr>
 *   <tr><td>{@code within(packagePattern)}</td><td>{@link PointcutExpression.Type#WITHIN}</td>
 *       <td>{@code within(com.example..)}</td></tr>
 *   <tr><td>{@code subclassOf(className)}</td><td>{@link PointcutExpression.Type#SUBCLASS_OF}</td>
 *       <td>{@code subclassOf(com.example.BaseService)}</td></tr>
 *   <tr><td>{@code implementing(interfaceName)}</td><td>{@link PointcutExpression.Type#IMPLEMENTING}</td>
 *       <td>{@code implementing(java.io.Serializable)}</td></tr>
 *   <tr><td>{@code @args(annotationClassName, index, ...)}</td><td>{@link PointcutExpression.Type#AT_ARGS}</td>
 *       <td>{@code @args(com.example.Arg, 0)}</td></tr>
 *   <tr><td>{@code @target(annotationClassName)}</td><td>{@link PointcutExpression.Type#AT_TARGET}</td>
 *       <td>{@code @target(com.example.Target)}</td></tr>
 *   <tr><td>{@code call(retType class.method(params))}</td><td>{@link PointcutExpression.Type#CALL}</td>
 *       <td>{@code call(* com.example.Service.process(..))} — an alias for {@code execution(...)} in this
 *       framework (no call-site weaving; see {@link PointcutExpression#call(String, String, String, String)}).</td></tr>
 *   <tr><td>{@code handler(exceptionType)}</td><td>{@link PointcutExpression.Type#HANDLER}</td>
 *       <td>{@code handler(java.io.IOException)} — <b>placeholder</b>: catch-block weaving is not yet
 *       implemented, so this matches methods literally named {@code handler} and ignores
 *       {@code exceptionType} (see {@link PointcutExpression#handler(String)}).</td></tr>
 *   <tr><td>{@code cflow(expr)}</td><td>{@link PointcutExpression.Type#CFLOW}</td>
 *       <td>{@code cflow(execution(* com.example..*(..)))}</td></tr>
 *   <tr><td>{@code if(condition)}</td><td>{@link PointcutExpression.Type#IF}</td>
 *       <td>{@code if(args.length > 0)}</td></tr>
 *   <tr><td>{@code expr1 && expr2}</td><td>{@link PointcutExpression.Type#AND}</td>
 *       <td>{@code execution(* com.example..*(..)) && @annotation(com.example.Trace)}</td></tr>
 *   <tr><td>{@code expr1 || expr2}</td><td>{@link PointcutExpression.Type#OR}</td>
 *       <td>{@code within(com.example..) || within(org.example..)}</td></tr>
 * </table>
 *
 * <p>Parentheses may be used for grouping in composite expressions.
 *
 * @see PointcutExpression
 * @since 1.0.0
 */
public class PointcutParser {

  /** The shared singleton parser instance. */
  private static final PointcutParser INSTANCE = new PointcutParser();

  /** Method modifiers AspectJ permits before the return type; they do not affect matching here. */
  private static final java.util.List<String> VISIBILITY_MODIFIERS =
      java.util.Arrays.asList(
          "public", "protected", "private", "static", "final", "abstract", "synchronized");

  private PointcutParser() {
    // singleton
  }

  /**
   * Returns the shared parser instance.
   *
   * @return the singleton parser
   */
  public static PointcutParser getInstance() {
    return INSTANCE;
  }

  /**
   * Parses a pointcut expression string into a {@link PointcutExpression}.
   *
   * @param expression the expression string (e.g., {@code "execution(* com.example..*(..))"})
   * @return the parsed PointcutExpression
   * @throws IllegalArgumentException if the expression is null, empty, or malformed
   */
  public PointcutExpression parse(String expression) {
    ValidationUtils.requireNonEmpty(expression, "expression");
    return parseInternal(expression.trim());
  }

  private PointcutExpression parseInternal(String expr) {
    // Handle outer parentheses: (expr)
    expr = expr.trim();
    if (expr.startsWith("(") && findMatchingParen(expr, 0) == expr.length() - 1) {
      return parseInternal(expr.substring(1, expr.length() - 1).trim());
    }

    // Try to split by || (OR has lowest precedence)
    int orIndex = findOperatorIndex(expr, "||");
    if (orIndex >= 0) {
      PointcutExpression left = parseInternal(expr.substring(0, orIndex).trim());
      PointcutExpression right = parseInternal(expr.substring(orIndex + 2).trim());
      return PointcutExpression.or(left, right);
    }

    // Try to split by && (AND has higher precedence than OR)
    int andIndex = findOperatorIndex(expr, "&&");
    if (andIndex >= 0) {
      PointcutExpression left = parseInternal(expr.substring(0, andIndex).trim());
      PointcutExpression right = parseInternal(expr.substring(andIndex + 2).trim());
      return PointcutExpression.and(left, right);
    }

    // Handle NOT operator: !expr — highest precedence among logical operators
    if (expr.startsWith("!")) {
      String rest = expr.substring(1).trim();
      if (rest.isEmpty()) {
        throw new IllegalArgumentException("Invalid pointcut expression: dangling '!' operator");
      }
      PointcutExpression negated = parseInternal(rest);
      return PointcutExpression.not(negated);
    }

    // Parse atomic expression
    return parseAtomic(expr);
  }

  /**
   * Finds the index of a binary operator (&& or ||) at the top level (not inside parentheses).
   *
   * @param expr the expression string
   * @param operator the operator to find ("&&" or "||")
   * @return the index of the operator, or -1 if not found at top level
   */
  private int findOperatorIndex(String expr, String operator) {
    int depth = 0;
    for (int i = 0; i < expr.length(); i++) {
      char c = expr.charAt(i);
      if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
      } else if (depth == 0
          && i + operator.length() <= expr.length()
          && expr.substring(i, i + operator.length()).equals(operator)) {
        return i;
      }
    }
    return -1;
  }

  /**
   * Finds the closing parenthesis matching the one at the given index.
   *
   * @param expr the expression string
   * @param start the index of the opening parenthesis
   * @return the index of the closing parenthesis, or -1 if not found
   */
  private int findMatchingParen(String expr, int start) {
    int depth = 0;
    for (int i = start; i < expr.length(); i++) {
      if (expr.charAt(i) == '(') {
        depth++;
      } else if (expr.charAt(i) == ')') {
        depth--;
        if (depth == 0) {
          return i;
        }
      }
    }
    return -1;
  }

  private PointcutExpression parseAtomic(String expr) {
    if (expr.startsWith("execution(") && expr.endsWith(")")) {
      return parseExecution(expr.substring("execution(".length(), expr.length() - 1));
    }
    if (expr.startsWith("@annotation(") && expr.endsWith(")")) {
      String content = expr.substring("@annotation(".length(), expr.length() - 1).trim();
      return PointcutExpression.atAnnotation(content);
    }
    if (expr.startsWith("@within(") && expr.endsWith(")")) {
      String content = expr.substring("@within(".length(), expr.length() - 1).trim();
      return PointcutExpression.atWithin(content);
    }
    if (expr.startsWith("within(") && expr.endsWith(")")) {
      String content = expr.substring("within(".length(), expr.length() - 1).trim();
      return PointcutExpression.within(content);
    }
    if (expr.startsWith("subclassOf(") && expr.endsWith(")")) {
      String content = expr.substring("subclassOf(".length(), expr.length() - 1).trim();
      return PointcutExpression.subclassOf(content);
    }
    if (expr.startsWith("implementing(") && expr.endsWith(")")) {
      String content = expr.substring("implementing(".length(), expr.length() - 1).trim();
      return PointcutExpression.implementing(content);
    }
    if (expr.startsWith("@args(") && expr.endsWith(")")) {
      return parseAtArgs(expr);
    }
    if (expr.startsWith("@target(") && expr.endsWith(")")) {
      String content = expr.substring("@target(".length(), expr.length() - 1).trim();
      if (content.isEmpty()) {
        throw new IllegalArgumentException(
            "Invalid @target expression — expected annotation class name: " + expr);
      }
      return PointcutExpression.atTarget(content);
    }
    if (expr.startsWith("call(") && expr.endsWith(")")) {
      return parseCall(expr);
    }
    if (expr.startsWith("handler(") && expr.endsWith(")")) {
      String content = expr.substring("handler(".length(), expr.length() - 1).trim();
      return PointcutExpression.handler(content);
    }
    if (expr.startsWith("bean(") && expr.endsWith(")")) {
      String content = expr.substring("bean(".length(), expr.length() - 1).trim();
      if (content.isEmpty()) {
        throw new IllegalArgumentException("Invalid bean expression — expected a name pattern: " + expr);
      }
      return PointcutExpression.bean(content);
    }
    if (expr.startsWith("get(") && expr.endsWith(")")) {
      String content = expr.substring("get(".length(), expr.length() - 1).trim();
      if (content.isEmpty()) {
        throw new IllegalArgumentException("Invalid get expression — expected field name: " + expr);
      }
      return PointcutExpression.getField(content);
    }
    if (expr.startsWith("set(") && expr.endsWith(")")) {
      String content = expr.substring("set(".length(), expr.length() - 1).trim();
      if (content.isEmpty()) {
        throw new IllegalArgumentException("Invalid set expression — expected field name: " + expr);
      }
      return PointcutExpression.setField(content);
    }
    if (expr.startsWith("@this(") && expr.endsWith(")")) {
      String content = expr.substring("@this(".length(), expr.length() - 1).trim();
      if (content.isEmpty()) {
        throw new IllegalArgumentException(
            "Invalid @this expression — expected annotation class name: " + expr);
      }
      return PointcutExpression.atThis(content);
    }
    if (expr.startsWith("withincode(") && expr.endsWith(")")) {
      String content = expr.substring("withincode(".length(), expr.length() - 1).trim();
      if (content.isEmpty()) {
        throw new IllegalArgumentException(
            "Invalid withincode expression — expected class.method: " + expr);
      }
      // withincode(Class.method) names the enclosing method; wrap it as an execution expression
      // so the same matcher logic applies.
      PointcutExpression inner = parseInternal("execution(* " + content + "(..))");
      return PointcutExpression.withincode(inner);
    }
    if (expr.startsWith("cflowbelow(") && expr.endsWith(")")) {
      String content = expr.substring("cflowbelow(".length(), expr.length() - 1).trim();
      PointcutExpression inner = parseInternal(content);
      return PointcutExpression.cflowBelow(inner);
    }
    if (expr.startsWith("cflow(") && expr.endsWith(")")) {
      String content = expr.substring("cflow(".length(), expr.length() - 1).trim();
      PointcutExpression inner = parseInternal(content);
      return PointcutExpression.cflow(inner);
    }
    if (expr.startsWith("args(") && expr.endsWith(")")) {
      String content = expr.substring("args(".length(), expr.length() - 1).trim();
      if (content.isEmpty()) {
        throw new IllegalArgumentException("Invalid args expression — expected type pattern: " + expr);
      }
      return PointcutExpression.argsTypes(content);
    }
    if (expr.startsWith("target(") && expr.endsWith(")")) {
      String content = expr.substring("target(".length(), expr.length() - 1).trim();
      if (content.isEmpty()) {
        throw new IllegalArgumentException("Invalid target expression — expected type pattern: " + expr);
      }
      return PointcutExpression.targetType(content);
    }
    if (expr.startsWith("this(") && expr.endsWith(")")) {
      String content = expr.substring("this(".length(), expr.length() - 1).trim();
      if (content.isEmpty()) {
        throw new IllegalArgumentException("Invalid this expression — expected type pattern: " + expr);
      }
      return PointcutExpression.thisType(content);
    }
    if (expr.startsWith("if(") && expr.endsWith(")")) {
      String content = expr.substring("if(".length(), expr.length() - 1).trim();
      // A condition the runtime evaluator cannot parse used to match every call, silently widening
      // the hook. It is accepted here (rejecting the expression would break plugins that ship one
      // and rely on the old leniency) but named in the message, so the caller's log shows exactly
      // what was ignored. See PointcutExpression#isIfConditionSupported.
      if (!PointcutExpression.isIfConditionSupported(content)) {
        throw new IllegalArgumentException(
            "Invalid if() condition — supported forms are args.length > N, args.length >= N,"
                + " args != null, args == null, args[i] != null, result != null, exception != null: "
                + expr);
      }
      return PointcutExpression.ifCondition(content);
    }
    throw new IllegalArgumentException("Invalid pointcut expression: " + expr);
  }

  /**
   * Parses the content inside {@code execution(...)}.
   *
   * <p>Expected format: {@code returnType classPattern.methodPattern(paramPattern)}
   *
   * @param content the inner content (e.g., {@code "* com.example.Service.process(..)"})
   * @return an EXECUTION PointcutExpression
   */
  /** True for a whole-pattern "any class any method" like {@code *..*} or {@code *} / {@code ..}. */
  /** True when the pattern already selects classes (ends in "..*" or ".."), so the trailing "*" is
   * a class wildcard and there is no method segment to split off. */
  private static boolean endsWithClassWildcard(String pattern) {
    String s = pattern.trim();
    return s.endsWith("..*") || s.endsWith("..");
  }

  private static boolean isBareAnyWildcard(String qualified) {
    String s = qualified == null ? "" : qualified.trim();
    return s.equals("*..*") || s.equals("..") || s.equals("*") || s.equals("*.*");
  }

  /**
   * The dot separating class and method, skipping dots that are part of a {@code ..} wildcard.
   * Scanning from the end, a dot whose neighbour is also a dot is the second/first half of {@code
   * ..} and is not the separator; the first single dot after that is. This makes {@code
   * com.example..*.*} split at the last dot (class {@code com.example..*}, method {@code *}) while
   * never splitting inside {@code ..}.
   */
  private static int lastSeparatorDotNotInDoubleDot(String qualified) {
    for (int dot = qualified.length() - 1; dot >= 0; dot--) {
      if (qualified.charAt(dot) != '.') {
        continue;
      }
      boolean prevDot = dot > 0 && qualified.charAt(dot - 1) == '.';
      boolean nextDot = dot + 1 < qualified.length() && qualified.charAt(dot + 1) == '.';
      if (prevDot) {
        // this dot is the right half of "..": skip both halves
        dot--;
        continue;
      }
      if (nextDot) {
        // left half of "..": skip the whole wildcard and continue before it
        dot--;
        continue;
      }
      return dot;
    }
    return -1;
  }

  private PointcutExpression parseExecution(String content) {
    content = content.trim();

    // Find the last '(' that starts the parameter list
    int paramStart = content.lastIndexOf('(');
    int paramEnd = content.lastIndexOf(')');
    if (paramStart < 0 || paramEnd < 0 || paramEnd <= paramStart) {
      throw new IllegalArgumentException(
          "Invalid execution expression — missing parameter parentheses: execution("
              + content
              + ")");
    }

    String paramPattern = content.substring(paramStart + 1, paramEnd).trim();
    String beforeParams = content.substring(0, paramStart).trim();

    // Split returnType from classPattern.methodPattern
    // The first space separates return type from the qualified method pattern
    int spaceIdx = beforeParams.indexOf(' ');
    if (spaceIdx < 0) {
      throw new IllegalArgumentException(
          "Invalid execution expression — expected 'returnType class.method(params)': execution("
              + content
              + ")");
    }

    // AspectJ allows a leading visibility modifier ("public * X.m(..)"). It does not affect
    // matching here (methods are matched by name/signature), so drop it and read the return type
    // that follows. A single space is still required: "X.m(..)" with no return type stays malformed.
    int modSp = -1;
    for (String modifier : VISIBILITY_MODIFIERS) {
      if (beforeParams.startsWith(modifier + " ") && beforeParams.indexOf(' ', modifier.length() + 1) > 0) {
        modSp = beforeParams.indexOf(' ', modifier.length() + 1);
        break;
      }
    }
    if (modSp > 0) {
      spaceIdx = modSp;
    }
    String returnType = beforeParams.substring(0, spaceIdx).trim();
    String qualifiedMethod = beforeParams.substring(spaceIdx + 1).trim();

    // Split classPattern from methodPattern at the separator dot. AspectJ writes the separator as
    // the only dot that is not part of a ".." wildcard: "com.example..*.*" splits at the last dot.
    // A common mis-write, "*..*", has no method segment; treated below as "any class, any method"
    // rather than parsing the ".." dot as the separator (which yields a bogus "*. " class pattern).
    String classPattern;
    String methodPattern;
    if (isBareAnyWildcard(qualifiedMethod)) {
      classPattern = "*..*";
      methodPattern = "*";
    } else {
      int lastDot = lastSeparatorDotNotInDoubleDot(qualifiedMethod);
      // A class pattern that ends in "..*" or ".." already names classes, not a method: the common
      // AspectJ idiom "com.example..*(..)" (any class in the subtree, any method) has no method
      // segment after the last dot, so treat the whole thing as the class pattern and any method.
      String trimmed = qualifiedMethod.trim();
      if (endsWithClassWildcard(trimmed)) {
        classPattern = trimmed;
        methodPattern = "*";
      } else if (lastDot < 0) {
        throw new IllegalArgumentException(
            "Invalid execution expression — expected 'class.method': execution(" + content + ")");
      } else {
        classPattern = qualifiedMethod.substring(0, lastDot);
        methodPattern = qualifiedMethod.substring(lastDot + 1);
      }
    }

    return PointcutExpression.execution(returnType, classPattern, methodPattern, paramPattern);
  }

  /**
   * Parses the content inside {@code @args(...)}.
   *
   * <p>Expected format: {@code @args(annotationClassName, index, ...)} where index is a zero-based
   * argument position.
   *
   * @param expr the full expression including the {@code @args(} prefix
   * @return an AT_ARGS PointcutExpression
   */
  private PointcutExpression parseAtArgs(String expr) {
    String content = expr.substring("@args(".length(), expr.length() - 1).trim();
    int firstComma = content.indexOf(',');
    if (firstComma < 0) {
      throw new IllegalArgumentException(
          "Invalid @args expression — expected '@args(annotationClassName, index)': " + expr);
    }
    String annotationClassName = content.substring(0, firstComma).trim();
    String indexesPart = content.substring(firstComma + 1).trim();
    if (indexesPart.isEmpty()) {
      throw new IllegalArgumentException(
          "Invalid @args expression — expected at least one argument index: " + expr);
    }
    String[] parts = indexesPart.split(",");
    int[] indexes = new int[parts.length];
    for (int i = 0; i < parts.length; i++) {
      String trimmed = parts[i].trim();
      if (trimmed.isEmpty()) {
        throw new IllegalArgumentException(
            "Invalid @args expression — empty argument index: " + expr);
      }
      try {
        indexes[i] = Integer.parseInt(trimmed);
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException(
            "Invalid @args expression — argument index is not an integer: " + expr, e);
      }
      if (indexes[i] < 0) {
        throw new IllegalArgumentException(
            "Invalid @args expression — argument index must be non-negative: " + expr);
      }
    }
    return PointcutExpression.atArgs(annotationClassName, indexes);
  }

  /**
   * Parses the content inside {@code call(...)}.
   *
   * <p>Expected format: {@code call(retType classPattern.methodPattern(paramPattern))}.
   *
   * @param expr the full expression including the {@code call(} prefix
   * @return a CALL PointcutExpression
   * @since 1.0.0
   */
  private PointcutExpression parseCall(String expr) {
    String content = expr.substring("call(".length(), expr.length() - 1).trim();

    // Find the last '(' that starts the parameter list
    int paramStart = content.lastIndexOf('(');
    int paramEnd = content.lastIndexOf(')');
    if (paramStart < 0 || paramEnd < 0 || paramEnd <= paramStart) {
      throw new IllegalArgumentException(
          "Invalid call expression — missing parameter parentheses: call(" + content + ")");
    }

    String paramPattern = content.substring(paramStart + 1, paramEnd).trim();
    String beforeParams = content.substring(0, paramStart).trim();

    // Split returnType from classPattern.methodPattern if present
    int spaceIdx = beforeParams.indexOf(' ');
    String returnType = null;
    String qualifiedMethod;
    if (spaceIdx >= 0) {
      returnType = beforeParams.substring(0, spaceIdx).trim();
      qualifiedMethod = beforeParams.substring(spaceIdx + 1).trim();
    } else {
      qualifiedMethod = beforeParams;
    }

    // Split classPattern from methodPattern at the last '.'
    int lastDot = qualifiedMethod.lastIndexOf('.');
    if (lastDot < 0) {
      throw new IllegalArgumentException(
          "Invalid call expression — expected 'class.method': call(" + content + ")");
    }

    String classPattern = qualifiedMethod.substring(0, lastDot);
    String methodPattern = qualifiedMethod.substring(lastDot + 1);

    return PointcutExpression.call(returnType, classPattern, methodPattern, paramPattern);
  }
}
