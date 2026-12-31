package com.github.cc11001100.weavergirl.api.status;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Process-wide record of hook definitions that were registered but never fired.
 *
 * <p>This is the read side of the "definition never hit" watchdog. The engine's watchdog (in core)
 * writes one entry when a definition has sat past its grace window with zero invocations; the
 * diagnostics endpoint and the Prometheus exporter — which must not depend on core — read the same
 * entries through this API-level registry, exactly as they read counters through {@link
 * AgentStatusView}.
 *
 * <p>Entries are keyed by definition name and hold the latest report for it, so a definition that
 * is reported, then starts firing and goes quiet again replaces its earlier entry instead of
 * growing the map. The counters make the failure visible to a scrape without log parsing: {@link
 * #reportCount()} is cumulative, {@link #entries()} is the current set. {@link
 * #clearReport(String)} drops an entry when its definition fires again, so the set only ever holds
 * definitions that are not being hit right now.
 *
 * <p>Content is observation only; nothing here changes dispatch.
 *
 * @since 1.2.0
 */
public final class NeverHitRegistry {

  private static final ConcurrentHashMap<String, Entry> ENTRIES = new ConcurrentHashMap<>();
  private static final AtomicLong REPORTS = new AtomicLong(0);

  private NeverHitRegistry() {}

  /**
   * Record one report for a definition.
   *
   * <p>Called by the watchdog once per miss window. A null name is ignored: a definition without a
   * name is not addressable by counters, and the registration path already warns about it.
   *
   * @param definitionName the definition's unique name
   * @param pointcut the rendered pointcut, for the operator
   * @param quietMillis how long it has sat with zero invocations
   */
  public static void record(String definitionName, String pointcut, long quietMillis) {
    if (definitionName == null || definitionName.isEmpty()) {
      return;
    }
    ENTRIES.put(
        definitionName,
        new Entry(definitionName, pointcut, quietMillis, System.currentTimeMillis()));
    REPORTS.incrementAndGet();
  }

  /** Cumulative number of reports ever recorded, for a Prometheus counter. */
  public static long reportCount() {
    return REPORTS.get();
  }

  /**
   * The current reports, sorted by definition name so a scrape is stable.
   *
   * @return an immutable snapshot, never null
   */
  public static List<Entry> entries() {
    List<Entry> entries = new ArrayList<>(ENTRIES.values());
    Collections.sort(
        entries,
        new Comparator<Entry>() {
          @Override
          public int compare(Entry left, Entry right) {
            return left.definitionName().compareTo(right.definitionName());
          }
        });
    return Collections.unmodifiableList(entries);
  }

  /** Number of definitions currently reported, the size of a scrape's never-hit gauge series. */
  public static int size() {
    return ENTRIES.size();
  }

  /**
   * Drop a definition's entry because it has fired again.
   *
   * <p>Without this the map only ever grows: a hook that was reported, then fixed or simply started
   * being reached, would stay in {@code /diagnostics} and in the scrape for the life of the process,
   * and an operator reading those would keep seeing a problem that no longer exists. The cumulative
   * {@link #reportCount()} is deliberately not decremented — it is history, and a counter that goes
   * backwards breaks every rate() built on it.
   *
   * @param definitionName the definition that fired; null or blank is ignored
   */
  public static void clearReport(String definitionName) {
    if (definitionName != null && !definitionName.isEmpty()) {
      ENTRIES.remove(definitionName);
    }
  }

  /** Drop every entry and the counter. Tests use this so process-wide state cannot leak. */
  public static void clear() {
    ENTRIES.clear();
    REPORTS.set(0);
  }

  /** One reported definition. */
  public static final class Entry {
    private final String definitionName;
    private final String pointcut;
    private final long quietMillis;
    private final long detectedAtMillis;

    private Entry(
        String definitionName, String pointcut, long quietMillis, long detectedAtMillis) {
      this.definitionName = definitionName;
      this.pointcut = pointcut;
      this.quietMillis = quietMillis;
      this.detectedAtMillis = detectedAtMillis;
    }

    /** The definition's unique name, the key its counters are recorded under. */
    public String definitionName() {
      return definitionName;
    }

    /** The definition's pointcut, rendered. */
    public String pointcut() {
      return pointcut;
    }

    /** How long it had sat with zero invocations when it was reported. */
    public long quietMillis() {
      return quietMillis;
    }

    /** The same quiet window in whole seconds, for logs and text reports. */
    public long quietSeconds() {
      return quietMillis / 1000L;
    }

    /** Wall-clock time of the report. */
    public long detectedAtMillis() {
      return detectedAtMillis;
    }
  }
}
