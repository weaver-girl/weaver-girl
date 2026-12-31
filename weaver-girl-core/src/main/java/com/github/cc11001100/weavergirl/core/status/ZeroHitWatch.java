package com.github.cc11001100.weavergirl.core.status;

import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import com.github.cc11001100.weavergirl.api.status.AgentStatusHolder;
import com.github.cc11001100.weavergirl.api.status.AgentStatusView;
import com.github.cc11001100.weavergirl.api.status.InterceptorMetricsView;
import com.github.cc11001100.weavergirl.api.status.NeverHitRegistry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reports definitions that are registered but never fire.
 *
 * <p>Every other "the hook does not work" symptom the engine has had reduces to something visible:
 * a transform failure, a thrown callback, a class that could not be retransformed. A definition that
 * selects nothing observable is the one failure mode with no signal at all — the plugin says it is
 * loaded, the registry lists the definition, and nothing ever runs. The 2026-12-22 review listed
 * this as the last unfixed silent-failure surface, and gave two concrete product examples: an
 * {@code args()} definition that never wove (fixed separately), and a typo in a class name that a
 * customer believed was on.
 *
 * <p>The watchdog holds each definition's first-observation time and the invocation count it saw
 * then. A definition whose observed count stays at zero past the grace window is reported once; a
 * definition that was reported, then starts firing, and then goes quiet is reported again in the
 * window after the quiet one — so a hook toggled off mid-life is not lost.
 *
 * <p>A report goes to two places: a WARN line, and the {@link NeverHitRegistry} — which the
 * diagnostics endpoint and the Prometheus exporter read without depending on core, so a deployment
 * that only scrapes metrics can alert on a non-zero counter without parsing logs.
 *
 * <p>It is observation only: the scan never registers, unregisters or retransforms anything, and it
 * runs on a scheduler thread rather than on the hook path. The counters it reads are the same
 * {@link AgentStatus} counters the Prometheus and diagnostics endpoints already expose.
 *
 * <h3>Configuration</h3>
 *
 * <ul>
 *   <li>{@code -Dweavergirl.hook.zeroHitSeconds=N} — the grace window, default 30; {@code 0}
 *       disables the watchdog entirely (no thread, no reports);
 *   <li>{@code -Dweavergirl.hook.zeroHitScanSeconds=N} — how often a running watch looks, default 5;
 *   <li>{@code -Dweavergirl.hook.zeroHitIgnore=name1,name2*} — definitions to exempt. A plugin that
 *       registers against a library the deployment simply does not use is legitimately quiet, and
 *       its author can say so.
 * </ul>
 *
 * @since 1.2.0
 */
public final class ZeroHitWatch {

  private static final Logger log = LoggerFactory.getLogger(ZeroHitWatch.class);

  /** Default grace window, in seconds, overridable with {@code -Dweavergirl.hook.zeroHitSeconds}. */
  private static final int DEFAULT_GRACE_SECONDS = 30;

  /** Default scan interval, in seconds, overridable with {@code -Dweavergirl.hook.zeroHitScanSeconds}. */
  private static final long DEFAULT_SCAN_INTERVAL_MILLIS = 5_000L;

  /** How long a definition must be registered with zero hits before it is reported. */
  private long graceMillis = defaultGraceMillis();

  /**
   * Whether this instance is allowed to start a watch at all.
   *
   * <p>Separate from the grace window on purpose: {@code -Dweavergirl.hook.zeroHitSeconds=0} is the
   * documented off switch and must start no thread, while a test (or a caller that wants a report on
   * the next scan) sets a grace of 0 to mean "report immediately". Conflating the two made the
   * off switch also unusable as "no grace".
   */
  private boolean enabled = defaultGraceMillis() > 0L;

  /** Per-definition state this watchdog keeps between scans, keyed by definition name. */
  private final Map<String, MissState> misses = new ConcurrentHashMap<>();

  /** The definitions reported in the current miss window, so a scan does not repeat itself. */
  private final Set<String> reported = new HashSet<>();

  /** Definition names exempt from reporting; see {@link #setIgnoredNames}. */
  private final Set<String> ignored = new HashSet<>();

  /** The registry a running watch scans, or null when this instance is drive-by only. */
  private InterceptorRegistry registry;

  private final AtomicBoolean running = new AtomicBoolean(false);
  private ScheduledExecutorService scheduler;

  /**
   * Every watch running in this JVM, so a test that forgot to shut a bootstrapped engine down
   * cannot leave a thread reporting on shared definitions for the rest of the fork. Production
   * agents start exactly one watch and stop it on shutdown.
   */
  private static final Set<ZeroHitWatch> RUNNING =
      Collections.newSetFromMap(new ConcurrentHashMap<ZeroHitWatch, Boolean>());

  /**
   * The grace window: how long a definition may sit with zero hits before it is reported.
   *
   * @return the window in milliseconds
   */
  public long getGraceMillis() {
    return graceMillis;
  }

  /**
   * Sets the grace window.
   *
   * @param graceMillis milliseconds; a negative value is treated as 0
   */
  public void setGraceMillis(long graceMillis) {
    this.graceMillis = Math.max(0L, graceMillis);
  }

  /** The default grace window, from {@code -Dweavergirl.hook.zeroHitSeconds}. */
  static long defaultGraceMillis() {
    return Long.getLong("weavergirl.hook.zeroHitSeconds", (long) DEFAULT_GRACE_SECONDS) * 1000L;
  }

  /** Whether the watchdog is enabled at all: a grace of 0 seconds turns it off. */
  public static boolean isEnabledByDefault() {
    return defaultGraceMillis() > 0L;
  }

  /** Whether this instance may start a watch; see {@link #setEnabled(boolean)}. */
  public boolean isEnabled() {
    return enabled;
  }

  /**
   * Overrides the default enablement, for a caller that wants a zero grace window (report on the
   * next scan) rather than the off switch.
   *
   * @param enabled false to start no thread
   */
  public void setEnabled(boolean enabled) {
    this.enabled = enabled;
  }

  /** The scan interval, from {@code -Dweavergirl.hook.zeroHitScanSeconds}, never below 1 s. */
  static long scanIntervalMillis() {
    long seconds = Long.getLong("weavergirl.hook.zeroHitScanSeconds", 5L);
    return Math.max(1L, seconds) * 1000L;
  }

  /** Exempt definitions named by {@code -Dweavergirl.hook.zeroHitIgnore}. */
  public void setIgnoredNames(String commaSeparated) {
    ignored.clear();
    if (commaSeparated == null) {
      return;
    }
    for (String piece : commaSeparated.split(",")) {
      String name = piece.trim();
      if (!name.isEmpty()) {
        ignored.add(name);
      }
    }
  }

  /** Add one exempt definition name; the {@code *} wildcards of {@link #setIgnoredNames} apply. */
  public void ignore(String definitionName) {
    if (definitionName != null && !definitionName.isEmpty()) {
      ignored.add(definitionName);
    }
  }

  /**
   * Starts the periodic watch over {@code registry} on a daemon thread.
   *
   * <p>No-op when the watchdog is disabled — {@code -Dweavergirl.hook.zeroHitSeconds=0} is the
   * documented way to turn it off, and a disabled watchdog must not leave a thread behind either.
   *
   * @param registry the registry to watch
   * @return true when a thread was started
   */
  public boolean start(InterceptorRegistry registry) {
    if (!enabled) {
      log.info("Zero-hit watchdog disabled (weavergirl.hook.zeroHitSeconds=0)");
      return false;
    }
    if (!running.compareAndSet(false, true)) {
      return true;
    }
    this.registry = registry;
    setIgnoredNames(System.getProperty("weavergirl.hook.zeroHitIgnore"));
    long interval = scanIntervalMillis();
    RUNNING.add(this);
    scheduler =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "weaver-girl-zero-hit-watch");
              t.setDaemon(true);
              return t;
            });
    scheduler.scheduleAtFixedRate(this::tick, interval, interval, TimeUnit.MILLISECONDS);
    log.info(
        "Zero-hit watchdog started (grace {}s, scan {}s)", graceMillis / 1000L, interval / 1000L);
    return true;
  }

  /** Stops the periodic watch. Safe to call more than once. */
  public void stop() {
    if (running.compareAndSet(true, false)) {
      RUNNING.remove(this);
      if (scheduler != null) {
        scheduler.shutdownNow();
        scheduler = null;
      }
      log.info("Zero-hit watchdog stopped");
    }
  }

  /** Whether this instance's periodic watch is running. */
  public boolean isRunning() {
    return running.get();
  }

  /** Stop every watch still running. Production calls {@link #stop()}; this is for cleanup. */
  public static void stopAllForTest() {
    for (ZeroHitWatch watch : RUNNING) {
      watch.stop();
    }
    RUNNING.clear();
  }

  /** One scheduled pass: scan, then record every report. A failing tick must not kill the thread. */
  private void tick() {
    try {
      for (ZeroHit hit : scan(registry, System.currentTimeMillis())) {
        record(hit);
      }
    } catch (Throwable t) {
      log.debug("Zero-hit watchdog scan failed: {}", t.getMessage());
    }
  }

  /**
   * Scans the registry once.
   *
   * @param registry the registry whose definitions are watched
   * @param nowMillis the current wall-clock time, injected so a test can move it
   * @return definitions that just crossed their grace window with zero hits, in registration order
   */
  public List<ZeroHit> scan(InterceptorRegistry registry, long nowMillis) {
    if (registry == null) {
      return Collections.emptyList();
    }
    AgentStatusView status = AgentStatusHolder.get();
    Map<String, ? extends InterceptorMetricsView> metrics =
        status == null
            ? AgentStatus.getInstance().getInterceptorMetrics()
            : status.getInterceptorMetrics();
    List<ZeroHit> found = new ArrayList<>();
    Set<String> present = new HashSet<>();
    for (InterceptorDefinition definition : registry.getAllDefinitions()) {
      if (definition.getName() != null) {
        present.add(definition.getName());
      }
      ZeroHit hit = inspect(definition, metrics, nowMillis);
      if (hit != null) {
        found.add(hit);
      }
    }
    forgetWithdrawn(present);
    return found;
  }

  /**
   * Drops the per-definition state of definitions that are no longer registered.
   *
   * <p>A plugin reload can withdraw definitions while the process keeps running; without this the
   * miss map and the reported set grow with every reload, and a definition that is re-registered
   * under the same name would inherit a stale quiet window from its previous life.
   *
   * @param present the names registered at the time of the scan
   */
  private void forgetWithdrawn(Set<String> present) {
    List<String> withdrawn = new ArrayList<>();
    for (String name : misses.keySet()) {
      if (!present.contains(name)) {
        withdrawn.add(name);
      }
    }
    misses.keySet().retainAll(present);
    synchronized (reported) {
      reported.retainAll(present);
    }
    for (String name : withdrawn) {
      NeverHitRegistry.clearReport(name);
    }
  }

  /**
   * One definition's step of a scan.
   *
   * <p>All three pieces of state — the per-definition miss record, the reported set and the status
   * counters — are read and written under the {@code reported} monitor, so a scan and a concurrent
   * definition reload cannot leave a half-updated record behind.
   *
   * @return the report for this definition when it just crossed its grace window, else null
   */
  private ZeroHit inspect(
      InterceptorDefinition definition,
      Map<String, ? extends InterceptorMetricsView> metrics,
      long nowMillis) {
    String name = definition.getName();
    if (name == null || isIgnored(name)) {
      return null;
    }
    MissState state = misses.get(name);
    if (state == null) {
      MissState fresh = new MissState(nowMillis, invocationsOf(metrics, name));
      MissState prior = misses.putIfAbsent(name, fresh);
      state = prior != null ? prior : fresh;
    }
    synchronized (reported) {
      long observed = invocationsOf(metrics, name);
      if (observed != state.observedInvocations) {
        // The definition fired since the last look: it is not a miss any more, and the next
        // quiet window after this one is a new miss worth reporting. The entry it may still have
        // in the API registry describes a state that no longer holds, so it is withdrawn here —
        // /diagnostics and the scrape must not keep naming a definition that is being hit.
        state.observedInvocations = observed;
        state.quietSince = nowMillis;
        reported.remove(name);
        NeverHitRegistry.clearReport(name);
        return null;
      }
      if (reported.contains(name) || nowMillis - state.quietSince < graceMillis) {
        return null;
      }
      // A definition whose only observation is "it has already fired" is not in a miss: the
      // watcher has no idea when that call was, and reporting it at registration time would be a
      // false positive on every hook a busy application had exercised before the watch looked.
      // Its quiet period starts from the look that saw the count.
      if (state.observedInvocations > 0 && nowMillis <= state.quietSince) {
        return null;
      }
      reported.add(name);
      return ZeroHit.of(definition, nowMillis - state.quietSince);
    }
  }

  /**
   * Whether a definition is exempt.
   *
   * <p>The pattern language is deliberately tiny: an exact name, a trailing {@code *} for a prefix
   * ({@code jdbc.*}), a leading {@code *} for a suffix ({@code *.my-plugin}), and {@code *} on both
   * ends for a substring. Deployments use these to exempt a family of names they own or every
   * definition one third-party plugin registered.
   */
  private boolean isIgnored(String name) {
    for (String pattern : ignored) {
      if (matchesGlob(name, pattern)) {
        return true;
      }
    }
    return false;
  }

  /** Applies the pattern language described above; an unreadable pattern matches nothing. */
  private static boolean matchesGlob(String name, String pattern) {
    boolean leadingStar = pattern.startsWith("*");
    boolean trailingStar = pattern.length() > 1 && pattern.endsWith("*");
    if (leadingStar && trailingStar) {
      String needle = pattern.substring(1, pattern.length() - 1);
      return !needle.isEmpty() && name.contains(needle);
    }
    if (leadingStar) {
      return name.endsWith(pattern.substring(1));
    }
    if (trailingStar) {
      return name.startsWith(pattern.substring(0, pattern.length() - 1));
    }
    return pattern.equals(name);
  }

  /** How many times a definition's callbacks ran, per the status view. */
  private static long invocationsOf(
      Map<String, ? extends InterceptorMetricsView> metrics, String name) {
    InterceptorMetricsView view = metrics.get(name);
    return view == null ? 0L : view.getInvocations();
  }

  /**
   * Records one report on the standard channels: a WARN line, the diagnostics registry and a
   * Prometheus-visible metric.
   *
   * <p>The report itself is dropped when the same object was already recorded, so a caller cannot
   * inflate the counter by re-recording; the periodic watch creates one object per detected window
   * and records it once.
   *
   * @param hit one report from {@link #scan}
   * @return true when it was recorded, false when it had been recorded already
   */
  public static boolean record(ZeroHit hit) {
    if (hit == null || !hit.markRecorded()) {
      return false;
    }
    log.warn(
        "Hook definition '{}' has run for {}s with 0 invocations (pointcut: {}). It is registered"
            + " but selects nothing that ever fires — check the class/method names and the"
            + " target library's presence on the class path.",
        hit.definitionName(), hit.quietSeconds(), hit.pointcut());
    NeverHitRegistry.record(hit.definitionName(), hit.pointcut(), hit.quietMillis());
    return true;
  }

  /** Drops every remembered definition; call after a full reload if a fresh window is wanted. */
  void reset() {
    misses.clear();
    synchronized (reported) {
      reported.clear();
    }
  }

  /** A definition that has crossed its grace window with zero invocations. */
  public static final class ZeroHit {
    private final String definitionName;
    private final String pointcut;
    private final long quietMillis;
    private final AtomicBoolean recorded = new AtomicBoolean(false);

    private ZeroHit(String definitionName, String pointcut, long quietMillis) {
      this.definitionName = definitionName;
      this.pointcut = pointcut;
      this.quietMillis = quietMillis;
    }

    static ZeroHit of(InterceptorDefinition definition, long quietMillis) {
      return new ZeroHit(
          definition.getName(),
          String.valueOf(definition.getPointcut()),
          quietMillis);
    }

    /** The definition's unique name, the key its counters are recorded under. */
    public String definitionName() {
      return definitionName;
    }

    /** The definition's pointcut, rendered, so the operator sees what it selected. */
    public String pointcut() {
      return pointcut;
    }

    /** How long it has sat with zero invocations, in milliseconds. */
    public long quietMillis() {
      return quietMillis;
    }

    /** The same quiet period in whole seconds, for logs. */
    public long quietSeconds() {
      return quietMillis / 1000L;
    }

    /** Claims the record right exactly once; a second caller gets false. */
    boolean markRecorded() {
      return recorded.compareAndSet(false, true);
    }
  }

  /** Per-definition state between scans. Mutated only under the {@code reported} monitor. */
  private static final class MissState {
    /** When this definition was first observed, or when it last fired. */
    private long quietSince;
    /** The invocation count observed at that moment. */
    private long observedInvocations;

    MissState(long quietSince, long observedInvocations) {
      this.quietSince = quietSince;
      this.observedInvocations = observedInvocations;
    }
  }
}
