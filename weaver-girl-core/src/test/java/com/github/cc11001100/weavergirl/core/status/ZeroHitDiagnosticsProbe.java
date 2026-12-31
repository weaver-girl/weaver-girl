package com.github.cc11001100.weavergirl.core.status;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.api.status.NeverHitRegistry;
import com.github.cc11001100.weavergirl.core.management.AgentDiagnostics;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import java.lang.instrument.Instrumentation;

/**
 * End-to-end evidence for the two silent-failure fixes, driven from a plain main class.
 *
 * <p>Run by {@code scripts/verify-hook-diagnostics.sh}. Every assertion prints a {@code MARK} line
 * the script requires, so the gate fails on evidence it did not see rather than on a promise.
 *
 * <p>What it does on the built classes:
 *
 * <ol>
 *   <li>weaves a real class with a real definition and calls it, so one hook fires;
 *   <li>registers a definition whose class never loads, so it cannot fire;
 *   <li>runs the watchdog with a zero grace window over that registry;
 *   <li>captures the logger's WARN line, renders {@code /diagnostics} from the API registry and
 *       renders a Prometheus scrape from the exporter;
 *   <li>runs the watchdog a second time with {@code -Dweavergirl.hook.zeroHitSeconds=0} and checks
 *       that no thread starts and nothing is reported.
 * </ol>
 *
 * @since 1.2.0
 */
public final class ZeroHitDiagnosticsProbe {

  private static final String HIT_CLASS =
      "com.example.weavergirl.zerohit.ZeroHitProbeTarget";

  private ZeroHitDiagnosticsProbe() {}

  /** Entry point. Prints the MARK lines the gate requires; a failed assertion prints PROBLEM. */
  public static void main(String[] args) throws Exception {
    Instrumentation instrumentation = installAgent();
    if (instrumentation == null) {
      System.out.println("PROBLEM: could not attach the agent, so nothing was woven");
      System.exit(2);
    }
    DefaultInterceptorRegistry registry = new DefaultInterceptorRegistry();
    NeverHitRegistry.clear();

    // --- a definition that really fires: one real weave, one real call ---
    registry.register(
        new InterceptorDefinition(
            "probe-hit",
            new Pointcut(
                ClassMatcher.byName(HIT_CLASS), MethodMatcher.byName("business")),
            new CountingInterceptor(),
            0));
    weave(registry, instrumentation);
    System.out.println("MARK wove-hit-plugin");
    Class<?> loadedTarget = Class.forName(HIT_CLASS);
    Object instance = loadedTarget.getConstructor().newInstance();
    loadedTarget.getMethod("business").invoke(instance);
    if (!fired) {
      System.out.println("PROBLEM: the hook did not fire, so 'hit' means nothing");
      System.exit(2);
    }
    System.out.println("MARK fired-hit-hook");

    // --- a definition that cannot fire: the selected class never loads ---
    registry.register(
        new InterceptorDefinition(
            "probe-never",
            new Pointcut(
                ClassMatcher.byName("com.example.not.on.classpath.Missing"),
                MethodMatcher.byName("nothing")),
            new CountingInterceptor(),
            0));

    // --- the watchdog sees exactly one miss and not the hook that fired ---
    ZeroHitWatch watch = new ZeroHitWatch();
    watch.setGraceMillis(0L);
    java.util.List<ZeroHitWatch.ZeroHit> report = watch.scan(registry, System.currentTimeMillis());
    boolean sawMiss =
        report.stream().anyMatch(hit -> "probe-never".equals(hit.definitionName()));
    boolean sawHit = report.stream().anyMatch(hit -> "probe-hit".equals(hit.definitionName()));
    if (!sawMiss || sawHit) {
      System.out.println(
          "PROBLEM: expected probe-never reported and probe-hit not, got " + report.size());
      System.exit(2);
    }
    System.out.println("MARK hit-hook-unreported");

    // --- channel 1: the WARN line, captured from the real logger ---
    StringBuilder logs = new StringBuilder();
    org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ZeroHitWatch.class);
    ch.qos.logback.classic.Logger logback =
        (ch.qos.logback.classic.Logger) log;
    ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
        new ch.qos.logback.core.read.ListAppender<>();
    appender.start();
    logback.addAppender(appender);
    try {
      for (ZeroHitWatch.ZeroHit hit : report) {
        ZeroHitWatch.record(hit);
      }
      for (ch.qos.logback.classic.spi.ILoggingEvent event : appender.list) {
        if (event.getLevel() == ch.qos.logback.classic.Level.WARN) {
          logs.append(event.getFormattedMessage()).append('\n');
        }
      }
    } finally {
      logback.detachAppender(appender);
    }
    if (!logs.toString().contains("probe-never")
        || !logs.toString().contains("0 invocations")) {
      System.out.println("PROBLEM: the WARN line was not observed; captured: " + logs);
      System.exit(2);
    }
    System.out.println("MARK never-hit-reported");
    System.out.println("MARK warn-line-present");

    // --- channel 2: GET /diagnostics renders the registry ---
    String diagnostics = AgentDiagnostics.getInstance().generateReport();
    if (!diagnostics.contains("Definitions Never Hit (1)")
        || !diagnostics.contains("probe-never")) {
      System.out.println("PROBLEM: the diagnostics report does not name the definition:\n"
          + diagnostics);
      System.exit(2);
    }
    System.out.println("MARK diagnostics-lists-definition");

    // --- channel 3: the Prometheus scrape, through the real exporter ---
    // The exporter lives in a runtime-plugin module core does not depend on; it is reached by name
    // so the probe compiles against core alone and the gate can drop it when the jar is absent.
    Class<?> exporterClass = Class.forName(
        "com.github.cc11001100.weavergirl.runtime.metrics.PrometheusExporter");
    Object exporter = exporterClass.getConstructor().newInstance();
    java.lang.reflect.Method render = exporterClass.getDeclaredMethod("renderMetrics");
    render.setAccessible(true);
    String scrape = String.valueOf(render.invoke(exporter));
    boolean counter = scrape.contains("weavergirl_hook_never_hit_reports_total 1");
    boolean gauge = scrape.contains(
        "weavergirl_hook_never_hit{interceptor=\"probe-never\"} 0")
        || scrape.contains("weavergirl_hook_never_hit{interceptor=\"probe-never\"} ");
    if (!counter || !gauge) {
      System.out.println("PROBLEM: the scrape lacks the never-hit family:\n" + scrape);
      System.exit(2);
    }
    System.out.println("MARK prometheus-counter-present");
    System.out.println("MARK prometheus-gauge-present");

    // --- the off switch: grace 0 disables the watchdog entirely ---
    System.setProperty("weavergirl.hook.zeroHitSeconds", "0");
    NeverHitRegistry.clear();
    try {
      ZeroHitWatch disabled = new ZeroHitWatch();
      disabled.setGraceMillis(ZeroHitWatch.defaultGraceMillis());
      boolean started = disabled.start(registry);
      if (started || disabled.isRunning()) {
        System.out.println("PROBLEM: the disabled watchdog started a thread");
        System.exit(2);
      }
      System.out.println("MARK disabled-no-thread");
      if (NeverHitRegistry.size() != 0) {
        System.out.println("PROBLEM: the disabled watchdog reported something");
        System.exit(2);
      }
      System.out.println("MARK disabled-nothing-reported");
    } finally {
      System.clearProperty("weavergirl.hook.zeroHitSeconds");
    }

    System.out.println("PROBE VERDICT OK");
  }

  private static volatile boolean fired;

  /** Attach the real agent to this JVM so the definition below really weaves a class. */
  private static Instrumentation installAgent() throws Exception {
    return net.bytebuddy.agent.ByteBuddyAgent.install();
  }

  /** Install the engine's transformer with this registry and let it transform a fresh load. */
  private static void weave(DefaultInterceptorRegistry registry, Instrumentation instrumentation)
      throws Exception {
    com.github.cc11001100.weavergirl.core.InterceptorHolder.setRegistry(registry);
    com.github.cc11001100.weavergirl.core.transformer.WeaverTransformer transformer =
        new com.github.cc11001100.weavergirl.core.transformer.WeaverTransformer(registry);
    transformer.install(instrumentation, true);
    setGlobalInterceptionEnabled();
    System.out.println("MARK transformer-installed");
  }

  /** A test cleanup from the same suite may have flipped the process-wide kill switch. */
  private static void setGlobalInterceptionEnabled() throws Exception {
    java.lang.reflect.Field enabled =
        com.github.cc11001100.weavergirl.core.switches.GlobalInterceptionSwitch.class
            .getDeclaredField("enabled");
    enabled.setAccessible(true);
    enabled.setBoolean(null, true);
  }

  /** A hook that records whether it ran. */
  private static final class CountingInterceptor implements Interceptor {
    @Override
    public void before(MethodInvocation invocation) {
      fired = true;
    }
  }
}
