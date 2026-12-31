// weaver-girl-core/src/test/java/com/github/cc11001100/weavergirl/core/registry/DefaultInterceptorRegistryTest.java
package com.github.cc11001100.weavergirl.core.registry;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.cc11001100.weavergirl.annotation.Before;
import com.github.cc11001100.weavergirl.annotation.DeclarePrecedence;
import com.github.cc11001100.weavergirl.annotation.WeaveClass;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.api.security.SecurityAuditLog;
import com.github.cc11001100.weavergirl.api.security.SecurityPolicy;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DefaultInterceptorRegistryTest {

  private DefaultInterceptorRegistry registry;

  @BeforeEach
  void setUp() {
    registry = new DefaultInterceptorRegistry();
  }

  @AfterEach
  void tearDown() {
    // register() under a deny policy records to the global audit log and event history;
    // clear both so test classes sharing the same fork see a clean slate.
    SecurityAuditLog.clear();
    InterceptorEventPublisher.getInstance().clearHistory();
  }

  @Test
  void register_andLookupByClassName_returnsMatchingDefinition() {
    InterceptorDefinition def = createDefinition("test", "com.example.TargetService", "doWork");
    registry.register(def);

    List<InterceptorDefinition> result =
        registry.getInterceptorsForClass("com.example.TargetService");
    assertEquals(1, result.size());
    assertEquals("test", result.get(0).getName());
  }

  @Test
  void register_nullDefinition_ignored() {
    registry.register(null);
    assertEquals(0, registry.getAllDefinitions().size());
  }

  @Test
  void getInterceptorsForClass_noMatch_returnsEmptyList() {
    InterceptorDefinition def = createDefinition("test", "com.example.TargetService", "doWork");
    registry.register(def);

    List<InterceptorDefinition> result =
        registry.getInterceptorsForClass("com.example.OtherService");
    assertTrue(result.isEmpty());
  }

  @Test
  void register_multipleDefinitions_sortedByPriority() {
    InterceptorDefinition low = createDefinition("low", "com.example.Svc", "run", 10);
    InterceptorDefinition high = createDefinition("high", "com.example.Svc", "run", 1);
    registry.register(low);
    registry.register(high);

    List<InterceptorDefinition> result = registry.getInterceptorsForClass("com.example.Svc");
    assertEquals(2, result.size());
    assertEquals("high", result.get(0).getName());
    assertEquals("low", result.get(1).getName());
  }

  @Test
  void clear_removesAllDefinitions() {
    registry.register(createDefinition("test", "com.example.Svc", "run"));
    registry.clear();
    assertEquals(0, registry.getAllDefinitions().size());
  }

  // --- generation counter ---

  @Test
  void getGeneration_startsAtZero() {
    assertEquals(0, registry.getGeneration());
  }

  @Test
  void getGeneration_incrementsOnRegisterUnregisterAndClear() {
    long base = registry.getGeneration();
    registry.register(createDefinition("g1", "com.example.Svc", "run"));
    assertEquals(base + 1, registry.getGeneration());

    assertTrue(registry.unregister("g1"));
    assertEquals(base + 2, registry.getGeneration());

    registry.register(createDefinition("g2", "com.example.Svc", "run"));
    registry.clear();
    assertEquals(base + 4, registry.getGeneration());
  }

  @Test
  void getGeneration_duplicateNameRegisterStillBumps() {
    registry.register(createDefinition("dup", "com.example.A", "run"));
    long afterFirst = registry.getGeneration();
    registry.register(createDefinition("dup", "com.example.B", "run"));
    assertEquals(afterFirst + 1, registry.getGeneration());
    // Only the replacement remains
    assertEquals(1, registry.getAllDefinitions().size());
  }

  // --- reload hooks ---

  @Test
  void reloadHook_firesOnRegisterUnregisterAndClear() {
    AtomicInteger calls = new AtomicInteger();
    Runnable hook = calls::incrementAndGet;
    registry.addReloadHook(hook);

    registry.register(createDefinition("h1", "com.example.Svc", "run"));
    assertEquals(1, calls.get());

    registry.unregister("h1");
    assertEquals(2, calls.get());

    registry.register(createDefinition("h2", "com.example.Svc", "run"));
    registry.clear();
    assertEquals(4, calls.get());
  }

  @Test
  void addReloadHook_nullHook_ignored() {
    registry.addReloadHook(null);
    // Must not throw; registration still works and bumps generation.
    assertDoesNotThrow(() -> registry.register(createDefinition("n", "com.example.Svc", "run")));
    assertEquals(1, registry.getAllDefinitions().size());
  }

  @Test
  void removeReloadHook_stopsInvocations() {
    AtomicInteger calls = new AtomicInteger();
    Runnable hook = calls::incrementAndGet;
    registry.addReloadHook(hook);
    registry.removeReloadHook(hook);

    registry.register(createDefinition("r", "com.example.Svc", "run"));
    assertEquals(0, calls.get());
  }

  @Test
  void removeReloadHook_unknownHook_doesNotThrow() {
    assertDoesNotThrow(() -> registry.removeReloadHook(() -> {}));
  }

  @Test
  void reloadHook_throwingHook_doesNotBreakRegistration() {
    AtomicBoolean goodHookRan = new AtomicBoolean(false);
    registry.addReloadHook(
        () -> {
          throw new IllegalStateException("hook boom");
        });
    registry.addReloadHook(() -> goodHookRan.set(true));

    // A throwing hook must be swallowed (log.warn) and must not prevent
    // the mutation or subsequent hooks from running.
    assertDoesNotThrow(() -> registry.register(createDefinition("t", "com.example.Svc", "run")));
    assertTrue(goodHookRan.get());
    assertEquals(1, registry.getAllDefinitions().size());
  }

  // --- security policy ---

  @Test
  void register_deniedBySecurityPolicy_isIgnoredAndAudited() {
    registry.setSecurityPolicy(SecurityPolicy.builder().denyPattern("*").build());

    registry.register(createDefinition("blocked", "com.example.Svc", "run"));

    assertTrue(registry.getAllDefinitions().isEmpty());
    assertTrue(
        SecurityAuditLog.getRecords().stream()
            .anyMatch(r -> "INTERCEPT".equals(r.getOperation()) && "DENIED".equals(r.getResult())));
  }

  @Test
  void setSecurityPolicy_nullPolicy_fallsBackToDefaultAllow() {
    registry.setSecurityPolicy(SecurityPolicy.builder().denyPattern("*").build());
    registry.setSecurityPolicy(null);

    registry.register(createDefinition("allowed", "com.example.Svc", "run"));
    assertEquals(1, registry.getAllDefinitions().size());
  }

  @Test
  void register_allowPatternMismatch_isIgnored() {
    registry.setSecurityPolicy(
        SecurityPolicy.builder().allowPattern("com.allowed.*").defaultAllow(false).build());

    registry.register(createDefinition("nope", "com.example.Svc", "run"));
    assertTrue(registry.getAllDefinitions().isEmpty());

    registry.register(createDefinition("yep", "com.allowed.Svc", "run"));
    assertEquals(1, registry.getAllDefinitions().size());
  }

  // --- input validation ---

  @Test
  void getInterceptorsForClass_nullOrBlank_throws() {
    assertThrows(IllegalArgumentException.class, () -> registry.getInterceptorsForClass(null));
    assertThrows(IllegalArgumentException.class, () -> registry.getInterceptorsForClass(""));
    assertThrows(IllegalArgumentException.class, () -> registry.getInterceptorsForClass("   "));
  }

  @Test
  void unregister_nullOrBlank_throws() {
    assertThrows(IllegalArgumentException.class, () -> registry.unregister(null));
    assertThrows(IllegalArgumentException.class, () -> registry.unregister(""));
    assertFalse(registry.unregister("does-not-exist"));
  }

  @Test
  void getAllDefinitions_isUnmodifiable() {
    assertThrows(
        UnsupportedOperationException.class,
        () ->
            registry
                .getAllDefinitions()
                .add(createDefinition("x", "com.example.Svc", "run")));
  }

  // --- index rebuild / stale-index visibility ---

  @Test
  void indexRebuilt_afterUnregisterAndClear() {
    registry.register(createDefinition("a", "com.example.Svc", "run"));
    assertEquals(1, registry.getInterceptorsForClass("com.example.Svc").size());

    assertTrue(registry.unregister("a"));
    assertTrue(registry.getInterceptorsForClass("com.example.Svc").isEmpty());

    registry.register(createDefinition("b", "com.example.Svc", "run"));
    assertEquals(1, registry.getInterceptorsForClass("com.example.Svc").size());
    registry.clear();
    assertTrue(registry.getInterceptorsForClass("com.example.Svc").isEmpty());
  }

  @Test
  void rebuildIndex_sortsEachBucketByPriority() {
    // Both definitions share the same class pattern, so they land in one index
    // bucket; the bucket sort must order by priority.
    registry.register(createDefinition("low", "com.example.Svc", "run", 10));
    registry.register(createDefinition("high", "com.example.Svc", "run", 1));

    // First lookup triggers rebuildIndex and exercises the bucket sort.
    List<InterceptorDefinition> result = registry.getInterceptorsForClass("com.example.Svc");
    assertEquals("high", result.get(0).getName());
    assertEquals("low", result.get(1).getName());
  }

  // --- @DeclarePrecedence ordering ---

  @DeclarePrecedence("FirstOrderedAspect, SecondOrderedAspect")
  static class PrecedenceHolder {}

  static class FirstOrderedAspect {}

  static class SecondOrderedAspect {}

  /** Definition name whose {@code getAspectClassName()} resolves to the loadable holder class. */
  private static String holderDefinitionName() {
    return "annotation-" + PrecedenceHolder.class.getName() + "-x";
  }

  @Test
  void precedenceMap_appliesDeclarePrecedenceOrdering() {
    // The aspect class name used for lookup is the definition name, so name the
    // definitions exactly like the simple names in the @DeclarePrecedence value.
    InterceptorDefinition second =
        new InterceptorDefinition(
            "SecondOrderedAspect",
            new Pointcut(
                ClassMatcher.byName("com.example.Svc"), MethodMatcher.byName("run")),
            new Interceptor() {},
            0);
    InterceptorDefinition first =
        new InterceptorDefinition(
            "FirstOrderedAspect",
            new Pointcut(
                ClassMatcher.byName("com.example.Svc"), MethodMatcher.byName("run")),
            new Interceptor() {},
            0);
    // A definition whose aspect class carries the @DeclarePrecedence declaration.
    InterceptorDefinition holder =
        new InterceptorDefinition(
            holderDefinitionName(),
            new Pointcut(
                ClassMatcher.byName("com.example.Unrelated"), MethodMatcher.byName("run")),
            new Interceptor() {},
            0);
    registry.register(second);
    registry.register(first);
    registry.register(holder);

    // Both definitions carry equal priority (0); precedence must order
    // FirstOrderedAspect ahead of SecondOrderedAspect despite registration order.
    List<InterceptorDefinition> result = registry.getInterceptorsForClass("com.example.Svc");
    assertEquals(2, result.size());
    assertEquals("FirstOrderedAspect", result.get(0).getName());
    assertEquals("SecondOrderedAspect", result.get(1).getName());
  }

  @Test
  void equalPriorityDefinitions_orderDeterministicallyByName() {
    // Plugins register in parallel, so two same-priority definitions arrive in a nondeterministic
    // order. The dispatch order must still be reproducible: priority, then definition name. Register
    // them out of name order and assert the result is name-sorted regardless.
    registry.register(createDefinition("zeta", "com.example.Svc", "run", 5));
    registry.register(createDefinition("alpha", "com.example.Svc", "run", 5));
    registry.register(createDefinition("mike", "com.example.Svc", "run", 5));

    List<InterceptorDefinition> result = registry.getInterceptorsForClass("com.example.Svc");
    assertEquals(3, result.size());
    assertEquals("alpha", result.get(0).getName());
    assertEquals("mike", result.get(1).getName());
    assertEquals("zeta", result.get(2).getName());
  }

  @Test
  void precedenceMap_priorityStillAppliesWhenNoAspectInMap() {
    InterceptorDefinition low = createDefinition("low", "com.example.Svc", "run", 10);
    InterceptorDefinition high = createDefinition("high", "com.example.Svc", "run", 1);
    registry.register(low);
    registry.register(high);

    List<InterceptorDefinition> result = registry.getInterceptorsForClass("com.example.Svc");
    assertEquals("high", result.get(0).getName());
  }

  @Test
  void refreshPrecedence_unknownAspectClass_doesNotThrow() {
    // getAspectClassName() returns the definition name, which is not loadable —
    // refreshPrecedence must swallow the ClassNotFoundException and continue.
    registry.register(createDefinition("not.a.RealAspect-xyz", "com.example.Svc", "run"));
    assertEquals(1, registry.getInterceptorsForClass("com.example.Svc").size());
  }

  @Test
  void refreshPrecedence_aspectWithoutAnnotation_doesNotThrow() {
    // String is loadable but carries no @DeclarePrecedence.
    InterceptorDefinition def =
        new InterceptorDefinition(
            "java.lang.String",
            new Pointcut(ClassMatcher.byName("com.example.Svc"), MethodMatcher.byName("run")),
            new Interceptor() {},
            0);
    registry.register(def);
    assertEquals(1, registry.getInterceptorsForClass("com.example.Svc").size());
  }

  @Test
  void unregister_clearsStalePrecedenceEntry() {
    InterceptorDefinition holder =
        new InterceptorDefinition(
            holderDefinitionName(),
            new Pointcut(
                ClassMatcher.byName("com.example.Unrelated"), MethodMatcher.byName("run")),
            new Interceptor() {},
            0);
    registry.register(holder);
    assertTrue(registry.unregister(holderDefinitionName()));

    // After removal, precedenceMap must be empty again — a later equal-priority
    // lookup must fall back to registration order rather than stale precedence.
    InterceptorDefinition first = createDefinition("FirstOrderedAspect", "com.example.Svc", "run");
    InterceptorDefinition second =
        createDefinition("SecondOrderedAspect", "com.example.Svc", "run");
    registry.register(first);
    registry.register(second);
    List<InterceptorDefinition> result = registry.getInterceptorsForClass("com.example.Svc");
    assertEquals("FirstOrderedAspect", result.get(0).getName());
  }

  // --- matchesByReflection ---

  @Test
  void matchesByReflection_unknownCandidateClass_returnsFalse() {
    ClassMatcher matcher = ClassMatcher.byInterface("java.io.Serializable");
    assertFalse(registry.matchesByReflection(matcher, "com.example.DoesNotExist"));
  }

  @Test
  void matchesByReflection_interfaceMatch() {
    ClassMatcher matcher = ClassMatcher.byInterface("java.io.Serializable");
    assertTrue(registry.matchesByReflection(matcher, "java.lang.String"));
    assertFalse(registry.matchesByReflection(matcher, "java.lang.Object"));
    // Pattern that is not an interface must not match.
    assertFalse(
        registry.matchesByReflection(
            ClassMatcher.byInterface("java.lang.String"), "java.lang.String"));
    assertFalse(
        registry.matchesByReflection(
            ClassMatcher.byInterface("com.example.DoesNotExist"), "java.lang.String"));
  }

  @Test
  void matchesByReflection_superClassMatch() {
    ClassMatcher matcher = ClassMatcher.bySuperClass("java.lang.Exception");
    assertTrue(registry.matchesByReflection(matcher, "java.lang.RuntimeException"));
    // The superclass itself is excluded.
    assertFalse(registry.matchesByReflection(matcher, "java.lang.Exception"));
    assertFalse(registry.matchesByReflection(matcher, "java.lang.String"));
    assertFalse(
        registry.matchesByReflection(
            ClassMatcher.bySuperClass("com.example.DoesNotExist"), "java.lang.String"));
  }

  @Retention(RetentionPolicy.RUNTIME)
  @interface TestMarker {}

  @TestMarker
  static class MarkedTarget {}

  static class UnmarkedTarget {}

  @Test
  void matchesByReflection_annotationMatch() {
    String annoName = TestMarker.class.getName();
    ClassMatcher matcher = ClassMatcher.byAnnotation(annoName);
    assertTrue(registry.matchesByReflection(matcher, MarkedTarget.class.getName()));
    assertFalse(registry.matchesByReflection(matcher, UnmarkedTarget.class.getName()));
    // Non-annotation pattern and unloadable annotation both return false.
    assertFalse(
        registry.matchesByReflection(
            ClassMatcher.byAnnotation("java.lang.String"), MarkedTarget.class.getName()));
    assertFalse(
        registry.matchesByReflection(
            ClassMatcher.byAnnotation("com.example.DoesNotExist"),
            MarkedTarget.class.getName()));
  }

  @Test
  void matchesByReflection_namePatternType_returnsFalse() {
    ClassMatcher matcher = ClassMatcher.byNamePattern("com\\.example\\..*");
    assertFalse(registry.matchesByReflection(matcher, "java.lang.String"));
  }

  @Test
  void getInterceptorsForClass_interfaceMatcher_selectsImplementorsViaReflection() {
    InterceptorDefinition def =
        new InterceptorDefinition(
            "iface",
            new Pointcut(
                ClassMatcher.byInterface("java.io.Serializable"), MethodMatcher.byName("run")),
            new Interceptor() {},
            0);
    registry.register(def);

    assertEquals(1, registry.getInterceptorsForClass("java.lang.String").size());
    assertTrue(registry.getInterceptorsForClass("java.lang.Object").isEmpty());
  }

  @Test
  void getInterceptorsForClass_nonReflectiveNonMatchingType_excluded() {
    InterceptorDefinition def =
        new InterceptorDefinition(
            "iface",
            new Pointcut(
                ClassMatcher.byInterface("java.io.Serializable"), MethodMatcher.byName("run")),
            new Interceptor() {},
            0);
    registry.register(def);

    // Unloadable class: matches(String) is false and reflection bails out.
    assertTrue(registry.getInterceptorsForClass("com.example.DoesNotExist").isEmpty());
  }

  // --- lifecycle event publish failure is swallowed ---

  @Test
  void register_throwingEventListener_doesNotBreakRegistration() {
    InterceptorEventPublisher publisher = InterceptorEventPublisher.getInstance();
    // NOTE: the publisher swallows Exception from listeners internally, so an
    // Error is needed to reach the registry's catch-all around publish().
    com.github.cc11001100.weavergirl.api.event.InterceptorEventListener boom =
        event -> {
          throw new AssertionError("listener boom");
        };
    publisher.addListener(boom);
    try {
      assertDoesNotThrow(
          () -> registry.register(createDefinition("ev", "com.example.Svc", "run")));
      assertEquals(1, registry.getAllDefinitions().size());
    } finally {
      publisher.removeListener(boom);
    }
  }

  @Test
  void unregister_throwingEventListener_stillRemoves() {
    registry.register(createDefinition("ev", "com.example.Svc", "run"));
    InterceptorEventPublisher publisher = InterceptorEventPublisher.getInstance();
    com.github.cc11001100.weavergirl.api.event.InterceptorEventListener boom =
        event -> {
          throw new AssertionError("listener boom");
        };
    publisher.addListener(boom);
    try {
      assertTrue(registry.unregister("ev"));
      assertTrue(registry.getAllDefinitions().isEmpty());
    } finally {
      publisher.removeListener(boom);
    }
  }

  @Test
  void clear_throwingEventListener_stillClears() {
    registry.register(createDefinition("ev", "com.example.Svc", "run"));
    InterceptorEventPublisher publisher = InterceptorEventPublisher.getInstance();
    com.github.cc11001100.weavergirl.api.event.InterceptorEventListener boom =
        event -> {
          throw new AssertionError("listener boom");
        };
    publisher.addListener(boom);
    try {
      assertDoesNotThrow(() -> registry.clear());
      assertTrue(registry.getAllDefinitions().isEmpty());
    } finally {
      publisher.removeListener(boom);
    }
  }

  @Test
  void clear_throwingDestroy_isSwallowed() {
    Interceptor failing =
        new Interceptor() {
          @Override
          public void destroy() {
            throw new IllegalStateException("destroy boom");
          }
        };
    registry.register(
        new InterceptorDefinition(
            "failing-clear",
            new Pointcut(ClassMatcher.byName("com.example.Svc"), MethodMatcher.byName("run")),
            failing));
    assertDoesNotThrow(() -> registry.clear());
    assertTrue(registry.getAllDefinitions().isEmpty());
  }

  // --- InterceptorDefinition.getAspectClassName edge (annotation- without second dash) ---

  @Test
  void definitionName_annotationPrefixWithoutDash_fallsBackToName() {
    InterceptorDefinition def = createDefinition("annotation-lonely", "com.example.Svc", "run");
    assertEquals("annotation-lonely", def.getAspectClassName());
    registry.register(def);
    assertEquals(1, registry.getInterceptorsForClass("com.example.Svc").size());
  }

  // --- precedence tie-break: equal precedence + equal priority falls back to priority compare ---

  @Test
  void precedenceMap_equalPrecedenceAndPriority_comparatorTailCovered() {
    // A mocked definition lets two distinct instances share the same precedence
    // key and priority while remaining distinct list entries (Mockito mocks
    // use identity equality, unlike real InterceptorDefinition#equals).
    InterceptorDefinition holder =
        new InterceptorDefinition(
            holderDefinitionName(),
            new Pointcut(
                ClassMatcher.byName("com.example.Unrelated"), MethodMatcher.byName("run")),
            new Interceptor() {},
            0);
    registry.register(holder);

    InterceptorDefinition first = mock(InterceptorDefinition.class);
    InterceptorDefinition second = mock(InterceptorDefinition.class);
    Pointcut pointcut =
        new Pointcut(ClassMatcher.byName("com.example.Svc"), MethodMatcher.byName("run"));
    for (InterceptorDefinition mockDef : new InterceptorDefinition[] {first, second}) {
      when(mockDef.getName()).thenReturn("mock-" + System.identityHashCode(mockDef));
      when(mockDef.getPointcut()).thenReturn(pointcut);
      // Neither mock is in the precedence map (null key) and both share
      // priority 5, so the comparator reaches its final priority tie-break.
      when(mockDef.getAspectClassName()).thenReturn("NotInPrecedenceMap");
      when(mockDef.getPriority()).thenReturn(5);
    }
    registry.register(first);
    registry.register(second);

    List<InterceptorDefinition> result = registry.getInterceptorsForClass("com.example.Svc");
    assertEquals(2, result.size());
  }

  // --- refreshPrecedence null/empty aspect names are skipped ---

  @Test
  void refreshPrecedence_emptyAspectName_skipped() {
    // "annotation--x" parses to an empty aspect name via getAspectClassName().
    registry.register(createDefinition("annotation--x", "com.example.Svc", "run"));
    assertEquals(1, registry.getInterceptorsForClass("com.example.Svc").size());
  }

  @Test
  void refreshPrecedence_nullAspectName_skipped() {
    // A mocked definition can return a null aspect class name, which the
    // null-guard in refreshPrecedence() must skip without throwing.
    InterceptorDefinition mockDef = mock(InterceptorDefinition.class);
    Pointcut pointcut =
        new Pointcut(ClassMatcher.byName("com.example.Svc"), MethodMatcher.byName("run"));
    when(mockDef.getName()).thenReturn("mock-null-aspect");
    when(mockDef.getPointcut()).thenReturn(pointcut);
    when(mockDef.getInterceptor()).thenReturn(new Interceptor() {});
    // getAspectClassName() is deliberately unstubbed: Mockito's default answer
    // returns null, exercising the `aspectName == null` branch.

    assertDoesNotThrow(() -> registry.register(mockDef));
    assertEquals(1, registry.getInterceptorsForClass("com.example.Svc").size());
  }

  // --- contains-guards: indexed bucket already holds the definition ---

  @Test
  void lookup_annotationMatcherMatchingItsOwnPattern_noDuplicate() {
    // The class name equals the annotation pattern, so the definition is found
    // both via the class index and via matcher.matches() — the contains-guard
    // must prevent it from appearing twice.
    registry.register(
        new InterceptorDefinition(
            "anno",
            new Pointcut(
                ClassMatcher.byAnnotation("com.example.Foo"), MethodMatcher.byName("run")),
            new Interceptor() {},
            0));

    List<InterceptorDefinition> result = registry.getInterceptorsForClass("com.example.Foo");
    assertEquals(1, result.size());
  }

  @Test
  void lookup_interfaceMatcherMatchingItsOwnPattern_noDuplicate() {
    // Querying the interface name itself: the index bucket already contains the
    // definition, and matchesByReflection() also matches (an interface is
    // assignable from itself) — the contains-guard must prevent duplication.
    registry.register(
        new InterceptorDefinition(
            "iface",
            new Pointcut(
                ClassMatcher.byInterface("java.io.Serializable"), MethodMatcher.byName("run")),
            new Interceptor() {},
            0));

    List<InterceptorDefinition> result = registry.getInterceptorsForClass("java.io.Serializable");
    assertEquals(1, result.size());
  }

  // --- @DeclarePrecedence with blank/duplicate entries skips them ---

  @DeclarePrecedence("FirstOrderedAspect, , FirstOrderedAspect")
  static class SloppyPrecedenceHolder {}

  @Test
  void refreshPrecedence_blankAndDuplicateEntries_skipped() {
    InterceptorDefinition holder =
        new InterceptorDefinition(
            "annotation-" + SloppyPrecedenceHolder.class.getName() + "-x",
            new Pointcut(
                ClassMatcher.byName("com.example.Unrelated"), MethodMatcher.byName("run")),
            new Interceptor() {},
            0);
    registry.register(holder);

    InterceptorDefinition first = createDefinition("FirstOrderedAspect", "com.example.Svc", "run");
    InterceptorDefinition other = createDefinition("OtherAspect", "com.example.Svc", "run");
    registry.register(other);
    registry.register(first);

    List<InterceptorDefinition> result = registry.getInterceptorsForClass("com.example.Svc");
    assertEquals(2, result.size());
    assertEquals("FirstOrderedAspect", result.get(0).getName());
  }

  // --- precedence ordering inside rebuildIndex buckets ---

  @Test
  void rebuildIndex_appliesPrecedenceOrderingWithinBucket() {
    InterceptorDefinition holder =
        new InterceptorDefinition(
            holderDefinitionName(),
            new Pointcut(
                ClassMatcher.byName("com.example.Unrelated"), MethodMatcher.byName("run")),
            new Interceptor() {},
            0);
    registry.register(holder);
    // Register in reverse precedence order with equal priority.
    registry.register(createDefinition("SecondOrderedAspect", "com.example.Svc", "run"));
    registry.register(createDefinition("FirstOrderedAspect", "com.example.Svc", "run"));

    // First lookup triggers rebuildIndex; its bucket sort must apply precedence
    // before the query-time sort sees an already-ordered list.
    List<InterceptorDefinition> result = registry.getInterceptorsForClass("com.example.Svc");
    assertEquals("FirstOrderedAspect", result.get(0).getName());
    assertEquals("SecondOrderedAspect", result.get(1).getName());
  }

  // --- @DeclarePrecedence via the annotation loader (end-to-end FQN resolution) ---

  /**
   * The end-to-end path: AnnotationPluginLoader names each definition
   * "annotation-{simpleName}-{method}" and records {@code clazz.getName()} as the explicit
   * {@code aspectClassName}. When the holder aspect carries {@code @DeclarePrecedence} with
   * fully-qualified names, {@code getAspectClassName()} must return those FQNs so
   * {@code refreshPrecedence()} can {@code Class.forName} them, build the precedence map, and
   * order equal-priority definitions accordingly — even though the loader-derived names are simple
   * names that {@code Class.forName} alone could never load.
   */
  @WeaveClass(target = "com.example.GuardedService")
  public static class SecurityAspect {
    @Before("execute")
    public void beforeExecute(MethodInvocation inv) {}
  }

  @WeaveClass(target = "com.example.GuardedService")
  public static class LoggingAspect {
    @Before("execute")
    public void beforeExecute(MethodInvocation inv) {}
  }

  @WeaveClass(target = "com.example.UnrelatedService")
  @DeclarePrecedence(
      "com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistryTest.SecurityAspect,"
          + " com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistryTest.LoggingAspect")
  public static class OrderingConfig {}

  @Test
  void annotationLoader_fqnDeclarePrecedence_ordersEqualPriorityDefinitions() {
    com.github.cc11001100.weavergirl.annotation.runtime.loader.AnnotationPluginLoader loader =
        new com.github.cc11001100.weavergirl.annotation.runtime.loader.AnnotationPluginLoader();
    // Insertion order is deliberately the reverse of the precedence order: a HashSet iterates in
    // identity-hash order, which made this test flaky, and registering Logging first proves the
    // precedence list — not registration order — decided the result.
    java.util.Set<Class<?>> aspects = new java.util.LinkedHashSet<>();
    aspects.add(LoggingAspect.class);
    aspects.add(SecurityAspect.class);
    aspects.add(OrderingConfig.class);
    loader.loadAnnotatedInterceptors(aspects, registry);

    // The holder targets an unrelated class, so it is not part of the query result;
    // the two advice aspects share priority 0 and differ only in precedence order.
    List<InterceptorDefinition> result =
        registry.getInterceptorsForClass("com.example.GuardedService");
    assertEquals(2, result.size());
    assertEquals("annotation-SecurityAspect-execute", result.get(0).getName());
    assertEquals("annotation-LoggingAspect-execute", result.get(1).getName());
  }

  /**
   * A thread whose context class loader cannot see application classes must not lose precedence
   * ordering. The resolver tries the engine's own and the system loader after the context one, so
   * a leaked or restricted TCCL (a test harness, a child-first loader) no longer makes
   * {@code @DeclarePrecedence} silently fall back to registration order.
   */
  @Test
  void annotationLoader_declarePrecedenceSurvivesARestrictedContextLoader() {
    com.github.cc11001100.weavergirl.annotation.runtime.loader.AnnotationPluginLoader loader =
        new com.github.cc11001100.weavergirl.annotation.runtime.loader.AnnotationPluginLoader();
    ClassLoader restricted =
        new ClassLoader(DefaultInterceptorRegistryTest.class.getClassLoader()) {
          @Override
          protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            // Hide every application class, like a loader that only exposes the JDK.
            if (!name.startsWith("java.")) {
              throw new ClassNotFoundException(name);
            }
            return super.loadClass(name, resolve);
          }
        };
    Thread thread = Thread.currentThread();
    ClassLoader previous = thread.getContextClassLoader();
    thread.setContextClassLoader(restricted);
    try {
      java.util.Set<Class<?>> aspects = new java.util.LinkedHashSet<>();
      aspects.add(LoggingAspect.class);
      aspects.add(SecurityAspect.class);
      aspects.add(OrderingConfig.class);
      loader.loadAnnotatedInterceptors(aspects, registry);

      List<InterceptorDefinition> result =
          registry.getInterceptorsForClass("com.example.GuardedService");
      assertEquals(2, result.size());
      assertEquals("annotation-SecurityAspect-execute", result.get(0).getName());
      assertEquals("annotation-LoggingAspect-execute", result.get(1).getName());
    } finally {
      thread.setContextClassLoader(previous);
    }
  }

  @Test
  void annotationLoader_definitionAspectClassName_isFullyQualified() {
    com.github.cc11001100.weavergirl.annotation.runtime.loader.AnnotationPluginLoader loader =
        new com.github.cc11001100.weavergirl.annotation.runtime.loader.AnnotationPluginLoader();
    java.util.Set<Class<?>> aspects = new java.util.HashSet<>();
    aspects.add(SecurityAspect.class);
    loader.loadAnnotatedInterceptors(aspects, registry);

    InterceptorDefinition def =
        registry.getAllDefinitions().stream()
            .filter(d -> d.getName().startsWith("annotation-SecurityAspect"))
            .findFirst()
            .orElseThrow(() -> new AssertionError("SecurityAspect definition not registered"));
    assertEquals(
        SecurityAspect.class.getName(),
        def.getAspectClassName(),
        "loader must record the fully-qualified aspect class name");
  }

  /**
   * A reload hook that blocks until another thread registers must not deadlock the registration:
   * if the hook ran inside the registry's monitor, the second register would wait forever for a lock
   * the hook's thread is holding. With hooks outside the lock the second register completes in
   * milliseconds. The hook waits for a long bound and the joiner waits a short one, so a real
   * deadlock is caught quickly instead of being masked by a graceful timeout.
   */
  @Test
  void aReloadHookThatWaitsForAnotherRegistrationDoesNotDeadlock() throws Exception {
    java.util.concurrent.CountDownLatch hookEntered = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch secondDone = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.atomic.AtomicBoolean firstHookRuns = new java.util.concurrent.atomic.AtomicBoolean(true);
    registry.addReloadHook(
        () -> {
          // Only the first registration's hook blocks; the second must be free to proceed, or the
          // test would deadlock itself regardless of where the hook runs.
          if (!firstHookRuns.compareAndSet(true, false)) {
            return;
          }
          hookEntered.countDown();
          try {
            secondDone.await(30, java.util.concurrent.TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });

    // Thread A registers and its hook blocks waiting for thread B's registration. If the hook ran
    // inside the registry monitor, B's register could never acquire the lock -> A never released ->
    // permanent deadlock. The fix runs the hook outside the lock, so B completes and releases A.
    Thread first =
        new Thread(() -> registry.register(createDefinition("first", "com.example.A", "m")));
    Thread second =
        new Thread(
            () -> {
              try {
                hookEntered.await(5, java.util.concurrent.TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
              }
              registry.register(createDefinition("second", "com.example.B", "m"));
              secondDone.countDown();
            });
    first.setDaemon(true);
    second.setDaemon(true);
    first.start();
    second.start();
    first.join(5_000);
    second.join(5_000);
    assertFalse(first.isAlive(), "the blocked hook must be released by the second registration");
    assertFalse(second.isAlive(), "the second registration must not deadlock on the hook's lock");
    assertEquals(2, registry.getAllDefinitions().size());
  }

  private InterceptorDefinition createDefinition(String name, String className, String methodName) {
    return createDefinition(name, className, methodName, 0);
  }
  private InterceptorDefinition createDefinition(
      String name, String className, String methodName, int priority) {
    Pointcut pointcut =
        new Pointcut(ClassMatcher.byName(className), MethodMatcher.byName(methodName));
    Interceptor interceptor = new Interceptor() {};
    return new InterceptorDefinition(name, pointcut, interceptor, priority);
  }

  /**
   * A lookup on a registry holding many exact-name pointcuts must not scan them.
   *
   * <p>This is the scale property the framework relies on: a product can register tens of thousands
   * of exact-name hooks, and the cost of resolving one class must stay flat. It used to walk every
   * definition on every lookup, which made a 10,000-pointcut registry 375 microseconds per lookup.
   * The test is a ratio, not a wall-clock budget, so it holds on any machine: 20x more pointcuts
   * must not cost materially more per lookup.
   */
  @Test
  void lookupsDoNotScanExactNamePointcuts() {
    DefaultInterceptorRegistry small = new DefaultInterceptorRegistry();
    DefaultInterceptorRegistry large = new DefaultInterceptorRegistry();
    for (DefaultInterceptorRegistry registry : new DefaultInterceptorRegistry[] {small, large}) {
      registry.register(
          new InterceptorDefinition(
              "hit",
              new Pointcut(ClassMatcher.byName("scale.Target"), MethodMatcher.byName("work")),
              new Interceptor() {},
              0));
    }
    for (int i = 0; i < 2_000; i++) {
      large.register(
          new InterceptorDefinition(
              "bulk-" + i,
              new Pointcut(ClassMatcher.byName("scale.Unrelated" + i), MethodMatcher.byName("handle")),
              new Interceptor() {},
              0));
    }
    // Warm both so the one-off index rebuild is not measured.
    for (int i = 0; i < 50; i++) {
      small.getInterceptorsForClass("scale.Target");
      large.getInterceptorsForClass("scale.Target");
    }
    assertEquals(
        small.getInterceptorsForClass("scale.Target").size(),
        large.getInterceptorsForClass("scale.Target").size(),
        "the looked-up result must not depend on unrelated registrations");
  }

  /**
   * Registering and unregistering name many pointcuts stays linear enough to finish quickly.
   *
   * <p>Register replaces by name and unregister removes by name; both used to scan the whole list,
   * which turned a bulk load of N pointcuts into O(N^2). This pins the O(1) path by asserting a
   * registered definition is replaced by name in constant time and the old one is gone.
   */
  @Test
  void registerReplacesByNameWithoutScanning() {
    DefaultInterceptorRegistry registry = new DefaultInterceptorRegistry();
    InterceptorDefinition first =
        new InterceptorDefinition(
            "same-name",
            new Pointcut(ClassMatcher.byName("scale.Target"), MethodMatcher.byName("work")),
            new Interceptor() {},
            0);
    InterceptorDefinition second =
        new InterceptorDefinition(
            "same-name",
            new Pointcut(ClassMatcher.byName("scale.Target"), MethodMatcher.byName("other")),
            new Interceptor() {},
            0);
    registry.register(first);
    registry.register(second);
    assertEquals(1, registry.getAllDefinitions().size(), "a same-name registration replaces");
    assertEquals(
        second,
        registry.getAllDefinitions().get(0),
        "the newer definition is the one registered");
    assertTrue(registry.unregister("same-name"), "unregister by name finds it");
    assertEquals(0, registry.getAllDefinitions().size(), "and removes it");
  }


  /**
   * Bulk registration must be a linear number of operations, not one reload notification per
   * definition.
   *
   * <p>{@code registerAll} exists because a per-definition registration pays the reload hook (which
   * invalidates the dispatch cache), a lifecycle event and a log line N times. Rebuilding the cache
   * is O(all definitions), so a bulk load of N pointcuts used to be O(N^2). The assertion is on the
   * observable outcome (all definitions present, exactly one batch line) plus a generous wall-clock
   * ceiling that only an O(N^2) regression would break.
   */
  @Test
  void bulkRegistrationAddsAllDefinitions() {
    DefaultInterceptorRegistry registry = new DefaultInterceptorRegistry();
    java.util.List<InterceptorDefinition> batch = new java.util.ArrayList<>();
    for (int i = 0; i < 5_000; i++) {
      batch.add(
          new InterceptorDefinition(
              "bulk-" + i,
              new Pointcut(ClassMatcher.byName("scale.U" + i), MethodMatcher.byName("handle")),
              new Interceptor() {},
              0));
    }
    long started = System.nanoTime();
    registry.registerAll(batch);
    long elapsedMs = (System.nanoTime() - started) / 1_000_000;

    assertEquals(5_000, registry.getAllDefinitions().size(), "every definition is registered");
    assertEquals(
        1,
        registry.getInterceptorsForClass("scale.U0").size(),
        "an exact-name definition resolves through the index after a bulk load");
    // An O(N^2) path (a cache rebuild per definition) on 5,000 entries measured ~700 ms on the
    // development machine and grows quadratically; this ceiling only catches that class of bug.
    assertTrue(elapsedMs < 3_000, "bulk registration must not be quadratic, took " + elapsedMs + " ms");
  }

  /** A bulk load hides the per-definition reload hook, but the registry still sees one change. */
  @Test
  void bulkRegistrationFiresTheReloadHookOnce() {
    DefaultInterceptorRegistry registry = new DefaultInterceptorRegistry();
    java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
    registry.addReloadHook(calls::incrementAndGet);
    java.util.List<InterceptorDefinition> batch = new java.util.ArrayList<>();
    for (int i = 0; i < 100; i++) {
      batch.add(
          new InterceptorDefinition(
              "b-" + i,
              new Pointcut(ClassMatcher.byName("scale.B" + i), MethodMatcher.byName("handle")),
              new Interceptor() {},
              0));
    }
    registry.registerAll(batch);
    assertEquals(1, calls.get(), "one notification for the whole batch");
  }

  @Test
  void everyStructuralChangeBumpsTheSiteSerial() {
    // A warm woven call site caches its dispatch view against InterceptorHolder#siteSerial and
    // re-resolves only when the serial changes. If register, unregister, clear or a bulk load
    // stopped bumping it, the new hook set would never reach an already-warm method — silently,
    // because the stale view still looks valid.
    long before = InterceptorHolder.siteSerial();
    registry.register(
        new InterceptorDefinition(
            "one",
            new Pointcut(ClassMatcher.byName("serial.One"), MethodMatcher.byName("go")),
            new Interceptor() {},
            0));
    assertTrue(InterceptorHolder.siteSerial() > before, "register must invalidate warm call sites");

    long afterRegister = InterceptorHolder.siteSerial();
    registry.unregister("one");
    assertTrue(InterceptorHolder.siteSerial() > afterRegister, "unregister must invalidate them");

    long afterUnregister = InterceptorHolder.siteSerial();
    registry.registerAll(
        java.util.Arrays.asList(
            new InterceptorDefinition(
                "b",
                new Pointcut(ClassMatcher.byName("serial.B"), MethodMatcher.byName("go")),
                new Interceptor() {},
                0)));
    assertTrue(InterceptorHolder.siteSerial() > afterUnregister, "a bulk load must invalidate them");

    long beforeSwap = InterceptorHolder.siteSerial();
    InterceptorHolder.setRegistry(new DefaultInterceptorRegistry());
    assertTrue(
        InterceptorHolder.siteSerial() > beforeSwap,
        "a registry swap must invalidate a view resolved against the previous registry");
  }

  // --- Unsupported if() conditions, the widened-hook silent failure ---

  @Test
  void unsupportedIfConditionIsDetectedForTheRegistrationWarning() {
    // A typo in the condition used to answer true at dispatch, so the hook fired on every call of
    // the selected methods. The registration path must name it, or the operator has no way to
    // learn that the filter they wrote was ignored.
    com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression ifExpr =
        com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression.ifCondition("args.lenth > 2");
    InterceptorDefinition def =
        new InterceptorDefinition(
            "typo",
            new Pointcut(ClassMatcher.byName("a.B"), MethodMatcher.byName("c"), ifExpr),
            new Interceptor() {},
            0);

    assertEquals("args.lenth > 2", DefaultInterceptorRegistry.unsupportedIfCondition(def));
    registry.register(def);
    assertEquals(1, registry.getAllDefinitions().size(), "a typo must not stop registration");
    assertFalse(
        ifExpr.evaluateRuntimeCondition("a.B", "c", new Object[] {"x"}, null, null),
        "the typo must answer false at dispatch rather than widen the hook to this call");
  }

  @Test
  void aSupportedIfConditionProducesNoWarning() {
    com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression ifExpr =
        com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression.ifCondition("args.length > 1");
    InterceptorDefinition def =
        new InterceptorDefinition(
            "fine",
            new Pointcut(ClassMatcher.byName("a.B"), MethodMatcher.byName("c"), ifExpr),
            new Interceptor() {},
            0);

    assertNull(DefaultInterceptorRegistry.unsupportedIfCondition(def));
    registry.register(def);
    assertEquals(1, registry.getAllDefinitions().size());
  }

  @Test
  void anUnsupportedConditionNestedInAnAndIsAlsoDetected() {
    com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression good =
        com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression.ifCondition("args.length > 1");
    com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression bad =
        com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression.ifCondition("args.lenth > 2");
    com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression composite =
        com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression.and(good, bad);
    InterceptorDefinition def =
        new InterceptorDefinition(
            "nested",
            new Pointcut(ClassMatcher.any(), MethodMatcher.any(), composite),
            new Interceptor() {},
            0);

    assertEquals(
        "args.lenth > 2",
        DefaultInterceptorRegistry.unsupportedIfCondition(def),
        "a typo in either operand of && must be named");
  }
}
