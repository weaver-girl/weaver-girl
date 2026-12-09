package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/**
 * {@link MethodWeaver.Plan}'s selection predicate and its value fingerprint. These decide whether a
 * plan applies to a method and whether a re-weave is a no-op; both are pure and cheap to pin.
 */
class MethodWeaverPlanTest {

  private static MethodWeaver.Plan plan(String name, String descriptor) {
    return new MethodWeaver.Plan(
        name,
        descriptor,
        "appfixture/Hooks",
        MethodWeaver.Mode.STANDARD);
  }

  @Test
  void anExactNameAndDescriptorSelectsOnlyThatMethod() {
    MethodWeaver.Plan exact = plan("work", "(J)J");
    assertTrue(exact.matches("work", "(J)J"));
    assertFalse(exact.matches("work", "(I)I"), "a different descriptor does not match");
    assertFalse(exact.matches("other", "(J)J"), "a different name does not match");
  }

  @Test
  void aNullDescriptorMatchesAnyOverloadOfTheName() {
    MethodWeaver.Plan anyOverload = plan("work", null);
    assertTrue(anyOverload.matches("work", "(J)J"));
    assertTrue(anyOverload.matches("work", "()V"));
    assertFalse(anyOverload.matches("other", "()V"));
  }

  @Test
  void aWildcardPlanMatchesEveryNameAndDescriptor() {
    MethodWeaver.Plan wildcard = plan(null, null);
    assertTrue(wildcard.matches("anything", "(I)V"));
    assertTrue(wildcard.matches("<init>", "()V"));
  }

  @Test
  void theFingerprintDistinguishesEachFieldThatChangesTheBytes() {
    MethodWeaver.Plan a = plan("work", "(J)J");
    MethodWeaver.Plan same = plan("work", "(J)J");
    assertEquals(a.signature(), same.signature(), "equal plans have equal fingerprints");
    assertNotEquals(a.signature(), plan("other", "(J)J").signature());
    assertNotEquals(a.signature(), plan("work", "()V").signature());
    assertNotEquals(
        a.signature(),
        new MethodWeaver.Plan("work", "(J)J", "appfixture/Other", MethodWeaver.Mode.STANDARD)
            .signature());
    assertNotEquals(
        a.signature(),
        new MethodWeaver.Plan("work", "(J)J", "appfixture/Hooks", MethodWeaver.Mode.CARRY)
            .signature());
  }

  @Test
  void aComposedPlanFingerprintsItsFollowOn() {
    MethodWeaver.Plan rewrite =
        new MethodWeaver.Plan(
            "work", "(J)J", "appfixture/Hooks", MethodWeaver.Mode.REWRITE_ARGUMENTS);
    MethodWeaver.Plan followOn = plan("work", "(J)J");
    MethodWeaver.Plan composed =
        new MethodWeaver.Plan(
            "work", "(J)J", "appfixture/Hooks", MethodWeaver.Mode.REWRITE_ARGUMENTS,
            rewrite.hookNames(), followOn);
    assertNotEquals(
        composed.signature(), rewrite.signature(),
        "the follow-on is part of the fingerprint");
    assertEquals(followOn, composed.then());
    assertFalse(
        composed.signature().isEmpty());
  }

  @Test
  void theNamedFactoriesProduceTheDocumentedModes() {
    assertEquals(MethodWeaver.Mode.STANDARD,
        MethodWeaver.Plan.forMethod("work", "appfixture/Hooks").mode());
    assertEquals(MethodWeaver.Mode.NO_THROWABLE,
        MethodWeaver.Plan.forConstructors("appfixture/Hooks").mode());
    assertEquals(MethodWeaver.Mode.NO_THROWABLE,
        MethodWeaver.Plan.forStaticInitializer("appfixture/Hooks").mode());
    assertEquals(MethodWeaver.Mode.REWRITE_ARGUMENTS,
        MethodWeaver.Plan.forArgumentRewrite("work", "appfixture/Hooks").mode());
    assertEquals(MethodWeaver.Mode.CATCH,
        MethodWeaver.Plan.forCatch("work", "appfixture/Hooks").mode());
    assertEquals(MethodWeaver.Mode.FIELD_ACCESSOR,
        MethodWeaver.Plan.forFieldAccessor("work", "appfixture/Hooks").mode());
    assertEquals(MethodWeaver.Mode.CARRY,
        MethodWeaver.Plan.forCarry("work", "appfixture/Hooks").mode());
    assertEquals("<init>", MethodWeaver.Plan.forConstructors("x").methodName());
    assertEquals("<clinit>", MethodWeaver.Plan.forStaticInitializer("x").methodName());
  }

  @Test
  void hookNamesCarryTheDefaultSkipCheck() {
    MethodWeaver.Plan p = plan("work", null);
    assertEquals(MethodWeaver.ENTER, p.hookNames().enter);
    assertEquals(MethodWeaver.EXIT, p.hookNames().exit);
    assertEquals(MethodWeaver.THROWABLE, p.hookNames().throwable);
    assertEquals(MethodWeaver.SKIP_CHECK, p.hookNames().skipCheck);
  }
}
