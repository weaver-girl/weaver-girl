package com.github.cc11001100.weavergirl.core.status;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.api.status.AgentStatusHolder;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The "definition never hit" watchdog.
 *
 * <p>A definition that selects nothing — a typo in a class name, a matcher that needs a type no
 * class has, a plugin jar that registers against a library that was never present — is currently
 * invisible: registration succeeds, no callback ever runs, and the operator believes the feature is
 * on. This is the last silent-failure surface the 2026-12-22 review listed as unfixed.
 *
 * <p>The watchdog answers it by holding each definition's registration time and polling the
 * per-definition counters from {@link AgentStatus}: a definition past its grace window with zero
 * invocations is reported once, and is reported again when it starts being hit and then goes
 * quiet (a toggled feature, a reloaded plugin).
 */
class ZeroHitWatchTest {

  private DefaultInterceptorRegistry registry;
  private final String suffix = "-" + System.nanoTime();

  @org.junit.jupiter.api.BeforeEach
  void setUp() {
    // Report against the engine's real counters. A stub view installed by another test would read
    // as "nothing ever fired" here, which is exactly the answer the watchdog must not invent.
    AgentStatusHolder.set(AgentStatus.getInstance());
  }

  @AfterEach
  void tearDown() {
    registry = null;
  }

  private InterceptorDefinition definition(String name) {
    return new InterceptorDefinition(
        name + suffix,
        new Pointcut(ClassMatcher.byName("com.example.Nothing"), MethodMatcher.byName("call")),
        new NoopInterceptor(),
        0);
  }

  private String name(String base) {
    return base + suffix;
  }

  @Test
  void aDefinitionThatNeverFiresIsReportedAfterTheGraceWindow() {
    registry = new DefaultInterceptorRegistry();
    registry.register(definition("never-hit-a"));
    ZeroHitWatch watch = new ZeroHitWatch();
    watch.setGraceMillis(0L);

    List<ZeroHitWatch.ZeroHit> report = watch.scan(registry, 0L);

    assertEquals(1, report.size(), report.toString());
    assertEquals(name("never-hit-a"), report.get(0).definitionName());
    assertTrue(
        report.get(0).pointcut().contains("com.example.Nothing"),
        "the report must name the pointcut so the typo is visible: " + report.get(0).pointcut());
  }

  @Test
  void aDefinitionInsideItsGraceWindowIsNotReportedYet() {
    registry = new DefaultInterceptorRegistry();
    registry.register(definition("recently-registered"));
    ZeroHitWatch watch = new ZeroHitWatch();
    watch.setGraceMillis(10_000L);

    assertTrue(watch.scan(registry, 0L).isEmpty());
  }

  @Test
  void aDefinitionThatIsHitIsNotReportedAndItsCountersAreNotReset() {
    registry = new DefaultInterceptorRegistry();
    registry.register(definition("hit-once"));
    AgentStatus.getInstance().recordInterceptorInvocation(name("hit-once"), true, 10L);
    ZeroHitWatch watch = new ZeroHitWatch();
    watch.setGraceMillis(0L);

    assertTrue(watch.scan(registry, 0L).isEmpty());
    assertEquals(1, AgentStatus.getInstance().getInterceptorMetrics().get(name("hit-once")).getInvocations());
  }

  @Test
  void theSameDefinitionIsReportedOncePerMissWindow() {
    registry = new DefaultInterceptorRegistry();
    registry.register(definition("report-once"));
    ZeroHitWatch watch = new ZeroHitWatch();
    watch.setGraceMillis(0L);

    List<ZeroHitWatch.ZeroHit> first = watch.scan(registry, 0L);
    List<ZeroHitWatch.ZeroHit> second = watch.scan(registry, 1_000L);

    assertEquals(1, first.size());
    assertTrue(second.isEmpty(), "a repeated scan must not repeat the report: " + second);
  }

  @Test
  void aDefinitionReportedOnceIsReportedAgainAfterItStartsHittingAndStops() {
    registry = new DefaultInterceptorRegistry();
    registry.register(definition("comes-and-goes"));
    ZeroHitWatch watch = new ZeroHitWatch();
    watch.setGraceMillis(0L);

    assertEquals(1, watch.scan(registry, 0L).size());

    AgentStatus.getInstance().recordInterceptorInvocation(name("comes-and-goes"), true, 5L);
    assertTrue(watch.scan(registry, 1_000L).isEmpty(), "a hit clears the miss");

    // The next window observes no new invocation; a watcher that kept the first count would keep
    // answering "hit" for the rest of the process.
    List<ZeroHitWatch.ZeroHit> again = watch.scan(registry, 2_000L);
    assertEquals(1, again.size(), again.toString());
  }

  @Test
  void aDefinitionThatStartsFiringIsWithdrawnFromTheOperatorVisibleRegistry() {
    com.github.cc11001100.weavergirl.api.status.NeverHitRegistry.clear();
    try {
      registry = new DefaultInterceptorRegistry();
      registry.register(definition("fixed-later"));
      ZeroHitWatch watch = new ZeroHitWatch();
      watch.setGraceMillis(0L);

      ZeroHitWatch.ZeroHit hit = watch.scan(registry, 0L).get(0);
      assertTrue(ZeroHitWatch.record(hit));
      assertEquals(1, com.github.cc11001100.weavergirl.api.status.NeverHitRegistry.size());

      // The hook is fixed (or the library finally loaded): its next call must take the entry back
      // out of the report, or /diagnostics and the scrape keep reporting a problem that is over.
      AgentStatus.getInstance().recordInterceptorInvocation(name("fixed-later"), true, 1L);
      assertTrue(watch.scan(registry, 1_000L).isEmpty());
      assertEquals(
          0,
          com.github.cc11001100.weavergirl.api.status.NeverHitRegistry.size(),
          "a definition that fires again leaves the never-hit report");
      assertEquals(
          1,
          com.github.cc11001100.weavergirl.api.status.NeverHitRegistry.reportCount(),
          "the cumulative counter is history and must not go backwards");
    } finally {
      com.github.cc11001100.weavergirl.api.status.NeverHitRegistry.clear();
    }
  }

  @Test
  void anUnregisteredDefinitionDropsOutOfTheReport() {
    registry = new DefaultInterceptorRegistry();
    registry.register(definition("removed-later"));
    ZeroHitWatch watch = new ZeroHitWatch();
    watch.setGraceMillis(0L);

    assertEquals(1, watch.scan(registry, 0L).size());
    registry.unregister(name("removed-later"));
    assertTrue(watch.scan(registry, 1_000L).isEmpty(), "a withdrawn definition is not a problem");
  }

  @Test
  void aDefinitionReRegisteredUnderTheSameNameStartsAFreshWindow() {
    registry = new DefaultInterceptorRegistry();
    registry.register(definition("reloaded-plugin"));
    ZeroHitWatch watch = new ZeroHitWatch();
    watch.setGraceMillis(0L);

    assertEquals(1, watch.scan(registry, 0L).size(), "reported once in its first life");
    registry.unregister(name("reloaded-plugin"));
    assertTrue(watch.scan(registry, 1_000L).isEmpty(), "the withdrawn definition drops out");
    // A reload re-registers the same name. The fresh registration is a new window: it must be
    // reported again rather than inheriting the earlier life's "already reported" flag.
    registry.register(definition("reloaded-plugin"));
    List<ZeroHitWatch.ZeroHit> afterReload = watch.scan(registry, 2_000L);
    assertEquals(1, afterReload.size(), "a re-registered definition gets a fresh window: " + afterReload);
  }

  @Test
  void recordingAReportSoAHandlerSeesItDoesNotChangeTheScan() {
    registry = new DefaultInterceptorRegistry();
    registry.register(definition("recorded"));
    ZeroHitWatch watch = new ZeroHitWatch();
    watch.setGraceMillis(0L);

    ZeroHitWatch.ZeroHit hit = watch.scan(registry, 0L).get(0);
    assertNotNull(hit);
    assertTrue(ZeroHitWatch.record(hit), "the first record of a report is accepted");
    assertFalse(ZeroHitWatch.record(hit), "a second record of the same report is refused");
  }

  @Test
  void aRecordedReportReachesTheDiagnosticsRegistryAndTheScrapeCounter() {
    com.github.cc11001100.weavergirl.api.status.NeverHitRegistry.clear();
    try {
      registry = new DefaultInterceptorRegistry();
      registry.register(definition("on-the-wire"));
      ZeroHitWatch watch = new ZeroHitWatch();
      watch.setGraceMillis(0L);

      ZeroHitWatch.ZeroHit hit = watch.scan(registry, 5_000L).get(0);
      assertTrue(ZeroHitWatch.record(hit), "record must accept this report");

      // These are the two channels an operator actually reads: GET /diagnostics renders the
      // registry's entries as text, and the Prometheus exporter turns them into series.
      assertEquals(1, com.github.cc11001100.weavergirl.api.status.NeverHitRegistry.reportCount());
      java.util.List<com.github.cc11001100.weavergirl.api.status.NeverHitRegistry.Entry> entries =
          com.github.cc11001100.weavergirl.api.status.NeverHitRegistry.entries();
      assertEquals(1, entries.size());
      assertEquals(name("on-the-wire"), entries.get(0).definitionName());
      // The entry carries exactly what the report carried: the watch counted the quiet window
      // from the first look that saw the definition, not from process start.
      assertEquals(hit.quietMillis(), entries.get(0).quietMillis());
    } finally {
      com.github.cc11001100.weavergirl.api.status.NeverHitRegistry.clear();
    }
  }

  @Test
  void aGraceOfZeroSecondsDisablesTheWatchEntirely() {
    // The documented way to turn the feature off must not leave a thread behind either.
    System.setProperty("weavergirl.hook.zeroHitSeconds", "0");
    try {
      ZeroHitWatch watch = new ZeroHitWatch();
      watch.setGraceMillis(ZeroHitWatch.defaultGraceMillis());
      assertFalse(ZeroHitWatch.isEnabledByDefault());
      assertFalse(
          watch.start(new DefaultInterceptorRegistry()),
          "the documented off switch must start no thread");
      assertFalse(watch.isRunning());
    } finally {
      System.clearProperty("weavergirl.hook.zeroHitSeconds");
    }
    assertTrue(ZeroHitWatch.isEnabledByDefault(), "the default is on");
  }

  @Test
  void aStartedWatchReportsOnItsOwnThread() throws Exception {
    System.setProperty("weavergirl.hook.zeroHitScanSeconds", "1");
    try {
      registry = new DefaultInterceptorRegistry();
      registry.register(definition("async-report"));
      ZeroHitWatch watch = new ZeroHitWatch();
      watch.setGraceMillis(0L);
      watch.setEnabled(true);
      try {
        assertTrue(watch.start(registry));
        // The tick interval is one second at minimum; give the scheduler room for two.
        long deadline = System.currentTimeMillis() + 3_000L;
        while (System.currentTimeMillis() < deadline && !reported("async-report")) {
          Thread.sleep(20L);
        }
        assertTrue(
            reported("async-report"),
            "the watch thread must report the definition without anyone calling scan()");
      } finally {
        watch.stop();
        com.github.cc11001100.weavergirl.api.status.NeverHitRegistry.clear();
      }
      assertFalse(watch.isRunning());
    } finally {
      System.clearProperty("weavergirl.hook.zeroHitScanSeconds");
    }
  }

  private boolean reported(String base) {
    for (com.github.cc11001100.weavergirl.api.status.NeverHitRegistry.Entry entry :
        com.github.cc11001100.weavergirl.api.status.NeverHitRegistry.entries()) {
      if (name(base).equals(entry.definitionName())) {
        return true;
      }
    }
    return false;
  }

  @Test
  void anIgnoredDefinitionIsNeverReported() {
    registry = new DefaultInterceptorRegistry();
    registry.register(definition("quiet-on-purpose"));
    registry.register(definition("other-quiet-on-purpose"));
    ZeroHitWatch watch = new ZeroHitWatch();
    watch.setGraceMillis(0L);
    // An exact name exempts one definition; the trailing star exempts its whole family.
    watch.setIgnoredNames("other, quiet-on-purpose*, other-quiet-on-purpose*");

    List<ZeroHitWatch.ZeroHit> report = watch.scan(registry, 0L);
    assertTrue(
        report.isEmpty(),
        "an exempt definition must not be reported, exact and prefix patterns both: " + report);
  }

  @Test
  void aLeadingStarExemptsEveryDefinitionWithThatSuffix() {
    registry = new DefaultInterceptorRegistry();
    registry.register(definition("plugin-a-quiet-on-purpose"));
    ZeroHitWatch watch = new ZeroHitWatch();
    watch.setGraceMillis(0L);
    // The suffix form is what a deployment uses to exempt a whole plugin's tag at once; the
    // definition names carry a per-test suffix, so the pattern has to be anchored to the base name.
    watch.setIgnoredNames("*quiet-on-purpose" + suffix);

    List<ZeroHitWatch.ZeroHit> report = watch.scan(registry, 0L);
    assertTrue(
        report.isEmpty(), "a leading-star pattern exempts by suffix: " + report);
  }

  private static final class NoopInterceptor
      implements com.github.cc11001100.weavergirl.api.interceptor.Interceptor {
    @Override
    public void before(com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation invocation) {}

    @Override
    public void after(com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation invocation) {}
  }
}
