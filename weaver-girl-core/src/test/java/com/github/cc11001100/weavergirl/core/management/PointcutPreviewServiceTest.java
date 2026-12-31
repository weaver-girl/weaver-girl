package com.github.cc11001100.weavergirl.core.management;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.api.pointcut.PointcutPreviewResult;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * What a preview answers for each expression shape, decided from class files alone.
 *
 * <p>Every expression here is parsed by the real {@code PointcutParser} and decided by the engine's
 * own planner, so the test fails if the preview ever drifts from the weave. It also plants a type
 * whose static initializer throws: if any step of the preview defined a class, that error surfaces
 * when the test loads the type afterwards.
 */
class PointcutPreviewServiceTest {

  private static final ClassLoader FIXTURE_LOADER =
      PointcutPreviewServiceTest.class.getClassLoader();

  private static PointcutPreviewResult preview(String expression, String... classes) {
    return PointcutPreviewService.preview(
        expression, Arrays.asList(classes), FIXTURE_LOADER, new DefaultInterceptorRegistry());
  }

  @Test
  void executionSelectsTheNamedMethodOnly() {
    PointcutPreviewResult result =
        preview("execution(* com.example.preview.PreviewTarget.work(..))", "com.example.preview.PreviewTarget");

    assertNull(result.error(), "a valid expression must not be reported as an error");
    assertTrue(result.wouldWeave(), "the expression selects work(): " + result.notes());
    assertEquals(Arrays.asList("work"), names(result.matchedMethods()));
    assertEquals(
        Arrays.asList("com.example.preview.PreviewTarget"), result.matchedClasses());
    assertFalse(result.isRuntimeOnly(), "an execution expression is fully static");
    assertEquals(
        "com.example.preview.PreviewTarget",
        result.matchedMethods().get(0).className());
    assertNotNull(result.matchedMethods().get(0).descriptor(), "the plan carries the real signature");
  }

  @Test
  void withinSelectsEveryMethodButNoConstructor() {
    PointcutPreviewResult result = preview("within(com.example.preview.PreviewTarget)", "com.example.preview.PreviewTarget");

    assertTrue(result.wouldWeave(), "within() selects the class: " + result.notes());
    List<String> methods = names(result.matchedMethods());
    assertTrue(methods.contains("work"), "work must be woven: " + methods);
    assertTrue(methods.contains("name"), "name must be woven: " + methods);
    assertTrue(methods.contains("marked"), "marked must be woven: " + methods);
    assertTrue(methods.contains("helper"), "the static helper is a method too: " + methods);
    assertFalse(methods.contains("<init>"), "constructors are excluded: " + methods);
    assertFalse(methods.contains("<clinit>"), "the class initializer is excluded: " + methods);
    assertFalse(
        result.matchedMethods().get(0).isWildcard(),
        "the definition path names each method instead of a class-wide wildcard");
  }

  @Test
  void subclassOfIsDecidedFromTheClassFileHeader() {
    PointcutPreviewResult result = preview("subclassOf(com.example.preview.PreviewTarget)", "com.example.preview.PreviewChild");

    assertTrue(result.wouldWeave(), "the child extends the named type: " + result.notes());
    assertEquals(
        Arrays.asList("childWork"),
        names(result.matchedMethods()),
        "only the child's own method is declared here");
  }

  @Test
  void implementingIsDecidedFromTheClassFileHeader() {
    PointcutPreviewResult result = preview("implementing(com.example.preview.PreviewBase)", "com.example.preview.PreviewChild");

    assertTrue(result.wouldWeave(), "the child implements the interface through its superclass");
    assertTrue(names(result.matchedMethods()).contains("childWork"));
  }

  @Test
  void argsAloneIsReportedAsRuntimeOnlyAndClassWide() {
    PointcutPreviewResult result = preview("args(java.lang.String)", "com.example.preview.PreviewTarget");

    assertTrue(result.isRuntimeOnly(), "args() is decided per call, not from a class file");
    assertTrue(result.wouldWeave(), "the engine still weaves the class so the hook can decide at call time");
    assertFalse(result.matchedMethods().isEmpty());
    assertTrue(
        result.matchedMethods().get(0).isWildcard(),
        "a runtime-only definition gets a class-wide plan");
    assertTrue(
        notesSay(result, "evaluated per call"),
        "the notes must say the woven set is the widest dispatch can reach: " + result.notes());
  }

  @Test
  void andOfClassAndMethodSelectsJustThatMethod() {
    PointcutPreviewResult result =
        preview(
            "within(com.example.preview.PreviewTarget) && execution(* com.example.preview.PreviewTarget.marked(..))",
            "com.example.preview.PreviewTarget");

    assertTrue(result.wouldWeave());
    assertEquals(Arrays.asList("marked"), names(result.matchedMethods()));
  }

  @Test
  void anAnnotationMatcherIsDecidedFromTheMethodTable() {
    PointcutPreviewResult result =
        preview("@annotation(com.example.preview.PreviewMarked)", "com.example.preview.PreviewTarget");

    assertTrue(result.wouldWeave(), "marked() carries the annotation: " + result.notes());
    assertEquals(Arrays.asList("marked"), names(result.matchedMethods()));
  }

  @Test
  void atWithinReportsTheLoadedTypeLimitInsteadOfAFalseNoMatch() {
    PointcutPreviewResult result =
        preview("@within(com.example.preview.PreviewMarked)", "com.example.preview.PreviewTarget");

    // The registry can only answer a class-level annotation from a loaded type. The class here is
    // not annotated, so no method is selected — but the answer must be marked undecidable, not
    // presented as a certain "no match" that would read as a broken hook.
    assertTrue(result.wouldWeave() || result.isRuntimeOnly(), "an undecidable part is reported");
    assertTrue(
        notesSay(result, "@within/@target/@this"),
        "the note must name the designator that cannot be decided here: " + result.notes());
  }

  @Test
  void aSyntaxErrorIsAnErrorNotAnEmptyMatch() {
    PointcutPreviewResult result = preview("execution(:broken", "com.example.preview.PreviewTarget");

    assertNotNull(result.error(), "a malformed expression must be reported as an error");
    assertTrue(result.error().contains("Invalid"), "the parser's own message is carried: " + result.error());
    assertFalse(result.wouldWeave(), "an error is not a positive answer");
  }

  @Test
  void anUnknownIfConditionIsAnError() {
    PointcutPreviewResult result =
        preview("if(args.length > 100 || somethingElse)", "com.example.preview.PreviewTarget");

    assertNotNull(result.error(), "an if() the evaluator cannot parse must be reported: " + result.error());
    assertTrue(
        result.error().contains("if()") || result.error().contains("condition"),
        "the error names the condition: " + result.error());
  }

  @Test
  void aTypeTheAgentNeverRewritesIsExcludedNotUnmatched() {
    PointcutPreviewResult result = preview("within(java.lang.*)", "java.lang.String");

    assertFalse(result.wouldWeave(), "the JDK is never rewritten");
    assertTrue(
        notesSay(result, "never rewrites"),
        "the note must say why, not 'no match': " + result.notes());
  }

  @Test
  void aClassFileThatCannotBeReadIsUnreadableNotUnmatched() {
    PointcutPreviewResult result = preview("within(no.such.)", "no.such.Missing");

    assertFalse(result.wouldWeave());
    assertTrue(
        notesSay(result, "could not be read"),
        "a missing class file is unknown, not 'no match': " + result.notes());
  }

  @Test
  void anUnselectedClassIsANamedNoMatch() {
    PointcutPreviewResult result =
        preview("execution(* com.example.preview.PreviewChild.childWork(..))", "com.example.preview.PreviewTarget");

    assertFalse(result.wouldWeave());
    assertTrue(
        notesSay(result, "does not select this class"),
        "a readable class the expression skips is a plain no-match: " + result.notes());
  }

  @Test
  void thePreviewNeverDefinesTheClassItReads() throws Exception {
    // Previewing a type whose static initializer throws must succeed: the preview reads the
    // class file as a resource. If anything in the preview defined the class, loading it below
    // would succeed instead of throwing ExceptionInInitializerError.
    PointcutPreviewResult result = preview("within(com.example.preview.SideEffectInit)", "com.example.preview.SideEffectInit");
    assertTrue(result.wouldWeave(), "the class file was readable and selected: " + result.notes());
    assertEquals(Arrays.asList("work"), names(result.matchedMethods()));

    Throwable initializer = null;
    try {
      Class.forName(
          "com.example.preview.SideEffectInit",
          true,
          PointcutPreviewServiceTest.class.getClassLoader());
    } catch (ExceptionInInitializerError expected) {
      initializer = expected;
    }
    assertNotNull(
        initializer,
        "the preview must not have run the initializer; loading now must throw, or the preview"
            + " defined the class");
  }

  @Test
  void aCompetingLiveDefinitionIsNamedInANote() {
    DefaultInterceptorRegistry live = new DefaultInterceptorRegistry();
    live.register(
        new InterceptorDefinition(
            "another-plugin",
            new Pointcut(
                ClassMatcher.byName("com.example.preview.PreviewTarget"), MethodMatcher.any()),
            new Interceptor() {},
            0));

    PointcutPreviewResult result =
        PointcutPreviewService.preview(
            "execution(* com.example.preview.PreviewTarget.work(..))",
            Arrays.asList("com.example.preview.PreviewTarget"),
            FIXTURE_LOADER,
            live);

    assertTrue(result.wouldWeave());
    assertEquals(
        Arrays.asList("work"),
        names(result.matchedMethods()),
        "the plan list is the asked expression's alone, not the live set's");
    assertTrue(
        notesSay(result, "another-plugin"),
        "the live definition that also selects the class must be named: " + result.notes());
  }

  @Test
  void tooManyCandidatesAreRejectedRatherThanSilentlyTrimmed() {
    StringBuilder classes = new StringBuilder();
    for (int i = 0; i <= PointcutPreviewService.MAX_CLASSES; i++) {
      if (i > 0) {
        classes.append(',');
      }
      classes.append("com.example.preview.C").append(i);
    }
    PointcutPreviewResult result =
        PointcutPreviewService.preview(
            "within(com.example.preview.*)", split(classes.toString()), FIXTURE_LOADER, null);

    assertNotNull(result.error(), "a request past the cap is an error, not a partial answer");
    assertTrue(result.error().contains(String.valueOf(PointcutPreviewService.MAX_CLASSES)));
  }

  @Test
  void noClassesIsAnError() {
    PointcutPreviewResult result =
        PointcutPreviewService.preview("within(x)", Arrays.asList(), FIXTURE_LOADER, null);
    assertNotNull(result.error());
  }

  private static List<String> names(
      List<PointcutPreviewResult.MethodMatch> methods) {
    java.util.ArrayList<String> names = new java.util.ArrayList<>(methods.size());
    for (PointcutPreviewResult.MethodMatch match : methods) {
      names.add(match.method());
    }
    return names;
  }

  private static boolean notesSay(PointcutPreviewResult result, String fragment) {
    for (PointcutPreviewResult.ClassNote note : result.notes()) {
      if (note.reason() != null && note.reason().contains(fragment)) {
        return true;
      }
    }
    return false;
  }

  private static List<String> split(String commaSeparated) {
    return Arrays.asList(commaSeparated.split(","));
  }
}
