package com.github.cc11001100.weavergirl.api.pointcut;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/**
 * {@code args()/target()/this()} runtime pointcuts: parsed and evaluated against the actual argument
 * values and invoked object, with AspectJ semantics (subtype matching, {@code ..} and {@code *}).
 */
class WildcardRuntimePointcutTest {

  private static class Service {}

  /** Runtime argument markers for the @args test. */
  @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
  @java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE)
  @interface Marked {}

  @Marked
  static class MarkedImpl {}

  static class Unmarked {}
  private static final class SubService extends Service {}

  private boolean args(String expression, Object... arguments) {
    return PointcutParser.getInstance().parse(expression).toPointcut()
        .matchRuntime("com.example.Target", "call", null, arguments, null, null);
  }

  private boolean target(String expression, Object target) {
    return PointcutParser.getInstance().parse(expression).toPointcut()
        .matchRuntime("com.example.Target", "call", null, new Object[0], null, null, target);
  }

  @Test
  void argsMatchesByRuntimeTypeIncludingSubtypes() {
    // args(java.lang.CharSequence) matches a StringBuilder argument (subtype), as AspectJ does.
    assertTrue(args("args(java.lang.CharSequence)", new StringBuilder("x")));
    // A concrete non-subtype does not match.
    assertFalse(args("args(java.lang.CharSequence)", Integer.valueOf(1)));
    assertFalse(args("args(java.lang.String)", Integer.valueOf(1)));
    assertTrue(args("args(java.lang.String)", "hello"));
  }

  @Test
  void argsSupportsStarAndDoubleDot() {
    assertTrue(args("args(*)", "x"), "one argument matches *");
    assertFalse(args("args(*)", "x", "y"), "two arguments do not match a single *");
    assertFalse(args("args(*)"), "no arguments does not match a single *");
    assertTrue(args("args(.., java.lang.String)", "a", "b", "c"), ".. matches the leading args");
    assertTrue(args("args(java.lang.String, ..)", "a", "b", "c"), ".. matches the trailing args");
    assertTrue(args("args(..)"), "any argument list matches bare ..");
  }

  @Test
  void targetMatchesByRuntimeTypeIncludingSubtypes() {
    assertTrue(target("target(com.github.cc11001100.weavergirl.api.pointcut.WildcardRuntimePointcutTest$Service)",
        new SubService()), "subtype matches its supertype target pattern");
    assertTrue(target("target(*)", new Object()), "* matches any object");
    assertFalse(target("target(com.example.Unknown)", new Object()), "unknown type does not match");
    assertFalse(target("target(*)", null), "no target available does not match");
  }

  @Test
  void thisBehavesLikeTargetInAHookBase() {
    assertTrue(target("this(com.github.cc11001100.weavergirl.api.pointcut.WildcardRuntimePointcutTest$Service)",
        new Service()));
    assertFalse(target("this(*)", null));
  }

  @Test
  void cflowbelowParsesAndMatchesLikeCflow() {
    PointcutParser parser = PointcutParser.getInstance();
    com.github.cc11001100.weavergirl.api.pointcut.Pointcut viaBelow =
        parser.parse("cflowbelow(execution(* com.example.Caller.call(..)))").toPointcut();
    com.github.cc11001100.weavergirl.api.pointcut.Pointcut viaCflow =
        parser.parse("cflow(execution(* com.example.Caller.call(..)))").toPointcut();
    // Both are runtime conditions on an always-matching static matcher.
    assertEquals(com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.MatchType.ANY,
        viaBelow.getClassMatcher().getMatchType());
    // With no cflow context on the thread, neither matches a real caller, so both report false.
    assertFalse(viaBelow.matchRuntime("com.example.Target", "call", null, new Object[0], null, null));
    assertEquals(
        viaCflow.matchRuntime("com.example.Target", "call", null, new Object[0], null, null),
        viaBelow.matchRuntime("com.example.Target", "call", null, new Object[0], null, null),
        "cflow and cflowbelow evaluate the same caller check");
  }

  @Test
  void withincodeParsesAndMatchesTheEnclosingFrame() {
    PointcutParser parser = PointcutParser.getInstance();
    com.github.cc11001100.weavergirl.api.pointcut.Pointcut p =
        parser.parse("withincode(com.example.Caller.call)").toPointcut();
    assertEquals(com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.MatchType.ANY,
        p.getClassMatcher().getMatchType());
    // No cflow context on this thread: no enclosing frame, so it does not match.
    assertFalse(p.matchRuntime("com.example.Target", "call", null, new Object[0], null, null));
    assertThrows(IllegalArgumentException.class,
        () -> parser.parse("withincode()"));
  }

  @Test
  void atThisParsesLikeAtTarget() {
    PointcutParser parser = PointcutParser.getInstance();
    com.github.cc11001100.weavergirl.api.pointcut.Pointcut p =
        parser.parse("@this(com.example.Marker)").toPointcut();
    assertEquals(com.github.cc11001100.weavergirl.api.matcher.ClassMatcher.MatchType.ANNOTATION,
        p.getClassMatcher().getMatchType());
    assertEquals("com.example.Marker", p.getClassMatcher().getPattern());
    assertThrows(IllegalArgumentException.class, () -> parser.parse("@this()"));
  }

  @Test
  void executionAnyClassAnyMethodWildcardMatches() {
    PointcutParser parser = PointcutParser.getInstance();
    // The most common AspectJ/Spring spelling: any class, any method.
    com.github.cc11001100.weavergirl.api.pointcut.Pointcut all =
        parser.parse("execution(* *..*(..))").toPointcut();
    assertTrue(all.matches("com.example.Foo", "bar"),
        "execution(* *..*(..)) must match any class and method");
    assertTrue(all.matches("com.example.deep.pkg.Service", "doWork"));

    // The substring ".." belongs to the class wildcard, not the class/method separator:
    // execution(* com.example..*.*(..)) is "any class in com.example.* subtree, any method".
    com.github.cc11001100.weavergirl.api.pointcut.Pointcut subtree =
        parser.parse("execution(* com.example..*.*(..))").toPointcut();
    assertTrue(subtree.matches("com.example.deep.Foo", "bar"));
    assertFalse(subtree.matches("com.other.Foo", "bar"));
  }

  @Test
  void executionParameterSignatureIsHonored() {
    PointcutParser parser = PointcutParser.getInstance();
    // (..) means any parameters: name-only match.
    com.github.cc11001100.weavergirl.api.pointcut.Pointcut anyParams =
        parser.parse("execution(* com.example.S.process(..))").toPointcut();
    assertEquals(com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.MatchType.EXACT_NAME,
        anyParams.getMethodMatcher().getMatchType());
    // A concrete parameter list narrows to that signature, not every overload of the name.
    com.github.cc11001100.weavergirl.api.pointcut.Pointcut intOnly =
        parser.parse("execution(* com.example.S.process(int))").toPointcut();
    assertEquals(com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.MatchType.SIGNATURE,
        intOnly.getMethodMatcher().getMatchType());
    assertEquals("process(int)", intOnly.getMethodMatcher().getPattern());
  }

  @Test
  void beanMatchesByClassNameBecauseThereIsNoContainer() {
    PointcutParser parser = PointcutParser.getInstance();
    com.github.cc11001100.weavergirl.api.pointcut.Pointcut p =
        parser.parse("bean(*Service)").toPointcut();
    assertTrue(p.matches("com.example.UserService", "any"),
        "bean(*Service) matches a class whose name ends in Service");
    assertFalse(p.matches("com.example.Repository", "any"));
    assertThrows(IllegalArgumentException.class, () -> parser.parse("bean()"));
  }

  @Test
  void atArgsMatchesTheRuntimeArgumentTypeNotTheDeclaredType() {
    // @args(...) is Spring's runtime form: it matches when the actual argument object's class carries
    // the annotation, including a subtype whose declared type had none.
    com.github.cc11001100.weavergirl.api.pointcut.Pointcut p =
        PointcutParser.getInstance()
            .parse("@args(com.github.cc11001100.weavergirl.api.pointcut.WildcardRuntimePointcutTest$Marked, 0)")
            .toPointcut();
    // A static matcher that matches any method; the annotation check is at call time.
    assertEquals(com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.MatchType.ANY,
        p.getMethodMatcher().getMatchType());
    assertTrue(p.matchRuntime("C", "m", null, new Object[] {new MarkedImpl()}, null, null),
        "an annotated runtime argument matches");
    assertFalse(p.matchRuntime("C", "m", null, new Object[] {new Unmarked()}, null, null),
        "an unannotated runtime argument does not match");
    assertFalse(p.matchRuntime("C", "m", null, new Object[0], null, null),
        "a missing argument index does not match");
  }

  @Test
  void springStyleSpellingsAreAccepted() {
    PointcutParser parser = PointcutParser.getInstance();
    // "any class in the subtree, any method" written without the explicit ".*" method segment.
    com.github.cc11001100.weavergirl.api.pointcut.Pointcut subtree =
        parser.parse("execution(* com.example..*(..))").toPointcut();
    assertTrue(subtree.matches("com.example.deep.Foo", "bar"));
    assertFalse(subtree.matches("com.other.Foo", "bar"));
    // A leading visibility modifier is accepted and ignored for matching.
    com.github.cc11001100.weavergirl.api.pointcut.Pointcut withModifier =
        parser.parse("execution(public * com.example..*(..))").toPointcut();
    assertTrue(withModifier.matches("com.example.Foo", "bar"));
  }

  @Test
  void executionExpandsJavaLangSimpleNamesInParameterTypes() {
    PointcutParser parser = PointcutParser.getInstance();
    com.github.cc11001100.weavergirl.api.pointcut.Pointcut p =
        parser.parse("execution(* com.example.S.process(String))").toPointcut();
    assertEquals(com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.MatchType.SIGNATURE,
        p.getMethodMatcher().getMatchType());
    assertEquals("process(java.lang.String)", p.getMethodMatcher().getPattern(),
        "a bare String is expanded to java.lang.String so it matches the real type");
  }

  @Test
  void getAndSetMapToFieldMatchers() {
    PointcutParser parser = PointcutParser.getInstance();
    com.github.cc11001100.weavergirl.api.pointcut.Pointcut get =
        parser.parse("get(password)").toPointcut();
    assertEquals(com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.MatchType.CFIELD_GET,
        get.getMethodMatcher().getMatchType());
    assertEquals("password", get.getMethodMatcher().getPattern());
    com.github.cc11001100.weavergirl.api.pointcut.Pointcut set =
        parser.parse("set(password)").toPointcut();
    assertEquals(com.github.cc11001100.weavergirl.api.matcher.MethodMatcher.MatchType.CFIELD_SET,
        set.getMethodMatcher().getMatchType());
    assertThrows(IllegalArgumentException.class, () -> parser.parse("get()"));
    assertThrows(IllegalArgumentException.class, () -> parser.parse("set()"));
  }

  @Test
  void parsingRejectsEmptyPatterns() {
    assertThrows(IllegalArgumentException.class, () -> PointcutParser.getInstance().parse("args()"));
    assertThrows(IllegalArgumentException.class, () -> PointcutParser.getInstance().parse("target()"));
    assertThrows(IllegalArgumentException.class, () -> PointcutParser.getInstance().parse("this()"));
  }

  /**
   * cflowbelow() and withincode() read the same call stack cflow() does, so building either of them
   * must turn call-stack tracking on. Only {@code Type.CFLOW} used to do that, which meant a pointcut
   * that used cflowbelow(...) or withincode(...) alone never got a frame pushed and could never match
   * a real caller — it parsed, reported "any" class matcher, and silently fired zero times.
   */
  @Test
  void cflowBelowAndWithinCodeRequireCallStackTracking() throws Exception {
    java.lang.reflect.Field required =
        PointcutExpression.class.getDeclaredField("cflowTrackingRequired");
    required.setAccessible(true);
    // The flag is process-wide; start from false so the assertion is about this expression alone.
    required.set(null, false);
    try {
      PointcutParser.getInstance().parse("cflowbelow(execution(* com.example.Caller.call(..)))");
      assertTrue(PointcutExpression.isCflowTrackingRequired(), "cflowbelow must track the call stack");

      required.set(null, false);
      PointcutParser.getInstance().parse("withincode(com.example.Caller.call)");
      assertTrue(PointcutExpression.isCflowTrackingRequired(), "withincode must track the call stack");
    } finally {
      // Leave the process-wide flag as finding the test does not depend on: reset it so later tests
      // (and any full-suite run) start from the same default.
      required.set(null, false);
    }
  }
}
