package com.github.cc11001100.weavergirl.api.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The shared stack reader: one capture, the base's skip rules, and no drift between callers. */
class ThreadStacksTest {

  @Test
  void captureIncludesTheUtilityFrameAndItsCaller() {
    StackTraceElement[] frames = ThreadStacks.capture();
    assertNotNull(frames);
    assertTrue(frames.length >= 2, "the capture and its caller are on the stack");
    // Both capture paths record frame 0 as the ThreadStacks entry point: a Throwable omits the
    // frame that constructs it (so frame 0 is capture() rather than new Throwable()), and the
    // StackWalker backend skips its own strategy frame. A caller needs no index arithmetic.
    assertEquals(ThreadStacks.class.getName(), frames[0].getClassName(), "frame 0 is capture()");
    assertEquals(ThreadStacksTest.class.getName(), frames[1].getClassName(), "frame 1 is the caller");
  }

  @Test
  void depthIsTheCapturedLength() {
    // depth() and capture() both count from the ThreadStacks entry point, so depth() is exactly
    // the captured length — no "plus the depth call's own frame". The two runtimes are aligned to
    // the same frame 0 (see ThreadStacksWalkerStrategy), which is what makes one assertion cover
    // both. It used to be capture().length + 1, from when depth() wrapped capture().
    assertEquals(ThreadStacks.capture().length, ThreadStacks.depth());
  }

  @Test
  void aBoundedCaptureStopsAtTheBudget() {
    assertTrue(ThreadStacks.capture(1).length <= 1, "a one-frame budget returned more than one");
    StackTraceElement[] two = ThreadStacks.capture(2);
    assertTrue(two.length <= 2, "a two-frame budget returned more than two");
    // The bound is a prefix of the full capture, not a different stack.
    StackTraceElement[] all = ThreadStacks.capture();
    assertEquals(all[0].getClassName(), two[0].getClassName(), "the bound changed frame 0");
    assertEquals(all[1].getClassName(), two[1].getClassName(), "the bound changed frame 1");
  }

  @Test
  void aNonPositiveBudgetMeansEveryFrame() {
    assertEquals(
        ThreadStacks.capture().length, ThreadStacks.capture(0).length, "budget 0 did not mean all");
    assertEquals(
        ThreadStacks.capture().length, ThreadStacks.capture(-1).length, "a negative budget was honoured");
  }

  @Test
  void theBoundedSearchStopsWalkingAndFindsTheCaller() {
    StackTraceElement first = ThreadStacks.firstExternal(null);
    assertNotNull(first, "no application frame was found");
    assertEquals(ThreadStacksTest.class.getName(), first.getClassName());
    // The whole-search forms agree with the bounded one on this stack.
    StackTraceElement full = ThreadStacks.externalCaller(ThreadStacks.capture(), null);
    assertNotNull(full);
    assertEquals(first.getClassName(), full.getClassName());
    assertEquals(first.getMethodName(), full.getMethodName());
  }

  @Test
  void aBudgetTooSmallForTheAnswerReportsNull() {
    // The test class is frame 1; a one-frame budget sees only the ThreadStacks entry point.
    assertNull(ThreadStacks.firstExternal(null, 1), "the search read past its budget");
  }

  @Test
  void anExhaustedSearchIsNullRatherThanAStaleFrame() {
    assertNull(
        ThreadStacks.firstMatching((className, methodName) -> false),
        "a filter that never accepts still answered");
  }

  @Test
  void theCallerSearchHonoursTheFiltersOwnRule() {
    StackTraceElement[] frames = ThreadStacks.capture();
    StackTraceElement byName =
        ThreadStacks.firstMatching(
            (className, methodName) -> className.equals(ThreadStacksTest.class.getName()));
    assertNotNull(byName, "the filter's own rule was not applied");
    assertEquals(ThreadStacksTest.class.getName(), byName.getClassName());
    // The same rule over an already-captured array lands on the same frame.
    StackTraceElement fromArray =
        ThreadStacks.externalCaller(frames, null);
    assertEquals(fromArray.getClassName(), byName.getClassName());
  }

  @Test
  void theDefaultSearchBudgetIsUsableAsABudget() {
    int budget = ThreadStacks.defaultSearchBudget();
    assertTrue(budget > 0, "a non-positive default budget would mean 'walk everything'");
    // Passing it explicitly must not change the answer.
    assertEquals(
        ThreadStacks.firstExternal(null).getClassName(),
        ThreadStacks.firstExternal(null, budget).getClassName());
  }

  @Test
  void theFirstExternalFrameIsTheTestClassNotTheUtility() {
    StackTraceElement[] frames = ThreadStacks.capture();
    StackTraceElement caller = ThreadStacks.externalCaller(frames, null);
    assertNotNull(caller, "the test class is an application frame");
    assertEquals(ThreadStacksTest.class.getName(), caller.getClassName());
  }

  @Test
  void theTargetNameIsNeverTheAnswer() {
    // Skipping the target must not fall back to it. Everything above this test is the surefire
    // runner, which is infrastructure, so the honest answer is "no application frame" (null).
    StackTraceElement[] frames = ThreadStacks.capture();
    StackTraceElement caller =
        ThreadStacks.externalCaller(frames, ThreadStacksTest.class.getName());
    if (caller != null) {
      assertFalse(ThreadStacksTest.class.getName().equals(caller.getClassName()));
    }
  }

  @Test
  void bothRuntimesReportTheSameFrameZero() {
    // The Java 9 backend and the Java 8 Throwable path must hand back the same sequence: a
    // StackWalker records the method that called walk() (the strategy), a Throwable omits the
    // frame that constructs it. The strategy skips exactly one frame to make the two agree; if it
    // stopped doing that, every caller search would answer with the strategy class on Java 9+.
    StackTraceElement[] frames = ThreadStacks.capture();
    assertEquals(ThreadStacks.class.getName(), frames[0].getClassName(), "frame 0 is not ThreadStacks");
    for (StackTraceElement frame : frames) {
      assertFalse(
          frame.getClassName().endsWith("ThreadStacksWalkerStrategy"),
          "the strategy's own frame leaked into the capture: " + frame);
    }
  }

  @Test
  void theJava9BackendIsUsedWhenTheRuntimeHasIt() throws Exception {
    // Proves the multi-release entry actually resolves at run time (the test JVM is Java 9+).
    // On Java 8 there is no such class and this test is skipped by the assumption.
    try {
      Class.forName("com.github.cc11001100.weavergirl.api.util.ThreadStacksWalkerStrategy");
    } catch (ClassNotFoundException java8) {
      org.junit.jupiter.api.Assumptions.abort("no Java 9 backend on this runtime");
    }
    java.lang.reflect.Field backend = ThreadStacks.class.getDeclaredField("WALKER");
    backend.setAccessible(true);
    Object strategy = backend.get(null);
    assertNotNull(strategy, "the Java 9 backend exists but ThreadStacks did not pick it up");
  }

  @Test
  void infrastructureIsRecognisedByName() {
    assertTrue(ThreadStacks.isInfrastructure("java.lang.String"));
    assertTrue(ThreadStacks.isInfrastructure("jdk.internal.reflect.MethodAccessorImpl"));
    assertTrue(ThreadStacks.isInfrastructure("sun.reflect.GeneratedMethodAccessor1"));
    assertTrue(ThreadStacks.isInfrastructure("com.sun.net.httpserver.HttpServer"));
    assertTrue(ThreadStacks.isInfrastructure("net.bytebuddy.agent.ByteBuddyAgent"));
    assertTrue(ThreadStacks.isInfrastructure("com.github.cc11001100.weavergirl.api.taint.TaintBridge"));
    assertTrue(ThreadStacks.isInfrastructure("com.github.cc11001100.weavergirl.core.InterceptorHolder"));
    assertTrue(ThreadStacks.isInfrastructure(null));
    assertFalse(ThreadStacks.isInfrastructure("com.example.app.OrderService"));
    // A class that merely shares the first letters is an application class.
    assertFalse(ThreadStacks.isInfrastructure("javaxx.example.Service"));
    assertFalse(ThreadStacks.isInfrastructure("com.github.cc11001100.weavergirl.sample.Demo"));
    // Same package tree as ThreadStacks, but not the utility: an application class that lives
    // there must not be hidden by a package-prefix rule.
    assertFalse(ThreadStacks.isInfrastructure("com.github.cc11001100.weavergirl.api.util.AppThing"));
    // A nested class of a machinery class is machinery.
    assertTrue(ThreadStacks.isInfrastructure("com.github.cc11001100.weavergirl.api.taint.TaintBridge$Scope"));
    assertFalse(ThreadStacks.isInfrastructure("com.github.cc11001100.weavergirl.api.taint.TaintBridgeThing"));
  }

  @Test
  void theUtilitysOwnFramesAreNeverTheAnswer() {
    // capture() is called from this test; the scan skips ThreadStacks' frames so a product's
    // reporting does not point at the helper.
    StackTraceElement[] frames = ThreadStacks.capture();
    StackTraceElement caller = ThreadStacks.externalCaller(frames, null);
    assertNotNull(caller);
    assertFalse(caller.getClassName().equals(ThreadStacks.class.getName()), "the helper skipped itself");
  }
}
