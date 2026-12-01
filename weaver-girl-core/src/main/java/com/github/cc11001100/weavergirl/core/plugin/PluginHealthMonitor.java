package com.github.cc11001100.weavergirl.core.plugin;

import com.github.cc11001100.weavergirl.api.plugin.PluginHealthRegistry;
import com.github.cc11001100.weavergirl.api.plugin.PluginPerformanceTracker;
import com.github.cc11001100.weavergirl.api.plugin.PluginState;
import java.util.ArrayList;
import java.util.Collection;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The plugin health-check scheduler and its evaluation logic, split out of {@code
 * DefaultPluginManager} so the manager keeps only state transitions and the scheduler has one job.
 *
 * <p>Every {@code interval} it walks the active plugins, refreshes each one's cached metrics snapshot
 * and reports healthy / degraded / unhealthy to {@link PluginHealthRegistry}. The thresholds are
 * captured from the manager at construction, so the manager still owns the configuration.
 *
 * @since 1.0.0
 */
final class PluginHealthMonitor {

  private static final Logger log = LoggerFactory.getLogger(PluginHealthMonitor.class);

  private final Supplier<Collection<DefaultPluginManager.PluginEntry>> entries;
  private final long intervalSeconds;
  private final double degradedErrorRate;
  private final double unhealthyErrorRate;
  private final long degradedDurationMs;

  private final ScheduledExecutorService scheduler =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "weaver-girl-plugin-health-checker");
            t.setDaemon(true);
            return t;
          });

  PluginHealthMonitor(
      Supplier<Collection<DefaultPluginManager.PluginEntry>> entries,
      long intervalSeconds,
      double degradedErrorRate,
      double unhealthyErrorRate,
      long degradedDurationMs) {
    this.entries = entries;
    this.intervalSeconds = intervalSeconds;
    this.degradedErrorRate = degradedErrorRate;
    this.unhealthyErrorRate = unhealthyErrorRate;
    this.degradedDurationMs = degradedDurationMs;
  }

  /** Start the periodic check, or do nothing when {@code intervalSeconds <= 0}. */
  void start() {
    if (intervalSeconds <= 0) {
      log.info("[PluginManager] Health check scheduler disabled (interval <= 0)");
      return;
    }
    scheduler.scheduleAtFixedRate(
        this::evaluate, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
    log.info(
        "[PluginManager] Health check scheduler started (interval={}s, degradedErrorRate={}, "
            + "unhealthyErrorRate={}, degradedDurationMs={})",
        intervalSeconds,
        degradedErrorRate,
        unhealthyErrorRate,
        degradedDurationMs);
  }

  /**
   * Evaluate the health of every active plugin from its cached metrics. A plugin with fewer than ten
   * invocations is not judged yet and is reported healthy; a check that throws is logged, never
   * propagated (it runs on a scheduler thread).
   */
  void evaluate() {
    try {
      for (DefaultPluginManager.PluginEntry entry : new ArrayList<>(entries.get())) {
        if (entry.state != PluginState.ACTIVE) {
          continue;
        }
        entry.refreshMetrics();
        PluginPerformanceTracker.PluginMetricsSnapshot metrics = entry.metrics;
        if (metrics == null || metrics.getInvocationCount() < 10) {
          PluginHealthRegistry.reportHealthy(entry.plugin.name());
          continue;
        }

        double errorRate = metrics.getErrorRate();
        double avgDuration = metrics.getAvgDurationMs();

        if (errorRate >= unhealthyErrorRate) {
          PluginHealthRegistry.reportUnhealthy(
              entry.plugin.name(),
              String.format(
                  "Error rate %.2f%% exceeds threshold %.2f%%",
                  errorRate * 100,
                  unhealthyErrorRate * 100));
          log.warn(
              "[PluginManager] Plugin '{}' marked unhealthy: errorRate={}%, avgDuration={}ms",
              entry.plugin.name(),
              errorRate * 100,
              avgDuration);
        } else if (errorRate >= degradedErrorRate || avgDuration >= degradedDurationMs) {
          PluginHealthRegistry.reportDegraded(
              entry.plugin.name(),
              String.format(
                  "Error rate %.2f%% or avg duration %.2fms exceeds threshold",
                  errorRate * 100,
                  avgDuration));
          log.info(
              "[PluginManager] Plugin '{}' marked degraded: errorRate={}%, avgDuration={}ms",
              entry.plugin.name(),
              errorRate * 100,
              avgDuration);
        } else {
          PluginHealthRegistry.reportHealthy(entry.plugin.name());
        }
      }
    } catch (Throwable t) {
      log.error("[PluginManager] Health check evaluation failed: {}", t.getMessage(), t);
    }
  }

  /** Stop the scheduler, waiting briefly for the in-flight check, then interrupting it. */
  void stop() {
    scheduler.shutdown();
    try {
      if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
        scheduler.shutdownNow();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    log.info("[PluginManager] Health check scheduler stopped");
  }
}
