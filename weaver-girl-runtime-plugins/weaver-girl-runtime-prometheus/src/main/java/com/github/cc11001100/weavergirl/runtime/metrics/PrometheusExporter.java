package com.github.cc11001100.weavergirl.runtime.metrics;

import com.github.cc11001100.weavergirl.api.event.EventTransformerStats;
import com.github.cc11001100.weavergirl.api.event.EventTransformers;
import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventListener;
import com.github.cc11001100.weavergirl.api.metrics.MetricRegistry;
import com.github.cc11001100.weavergirl.api.metrics.MetricSnapshot;
import com.github.cc11001100.weavergirl.api.observability.ExtensionPerformanceTracker;
import com.github.cc11001100.weavergirl.api.observability.ExtensionStats;
import com.github.cc11001100.weavergirl.api.observability.HealthCheckResult;
import com.github.cc11001100.weavergirl.api.observability.HealthChecks;
import com.github.cc11001100.weavergirl.api.observability.HealthReport;
import com.github.cc11001100.weavergirl.api.observability.MetricCollector;
import com.github.cc11001100.weavergirl.api.observability.MetricPoint;
import com.github.cc11001100.weavergirl.api.observability.MetricProcessorStats;
import com.github.cc11001100.weavergirl.api.observability.MetricProcessors;
import com.github.cc11001100.weavergirl.api.observability.MetricSource;
import com.github.cc11001100.weavergirl.api.observability.MetricSources;
import com.github.cc11001100.weavergirl.api.observability.SpanSinkStats;
import com.github.cc11001100.weavergirl.api.observability.SpanSinks;
import com.github.cc11001100.weavergirl.api.plugin.PluginHealth;
import com.github.cc11001100.weavergirl.api.plugin.PluginHealthRegistry;
import com.github.cc11001100.weavergirl.api.plugin.PluginPerformanceTracker;
import com.github.cc11001100.weavergirl.api.sampling.SamplingStrategyRegistry;
import com.github.cc11001100.weavergirl.api.plugin.PluginInfo;
import com.github.cc11001100.weavergirl.api.plugin.PluginManager;
import com.github.cc11001100.weavergirl.api.status.AgentStatusHolder;
import com.github.cc11001100.weavergirl.api.status.AgentStatusView;
import com.github.cc11001100.weavergirl.api.status.InterceptorMetricsView;
import com.github.cc11001100.weavergirl.api.status.NeverHitRegistry;
import com.github.cc11001100.weavergirl.api.tracing.SpanProcessorStats;
import com.github.cc11001100.weavergirl.api.tracing.SpanProcessors;
import com.github.cc11001100.weavergirl.api.tracing.TracingMetrics;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ClassLoadingMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.RuntimeMXBean;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Built-in Prometheus metrics exporter. Listens to InterceptorEvents and exposes metrics at a
 * /metrics HTTP endpoint in Prometheus text exposition format.
 *
 * <p>Enable with agent argument: {@code metricsPort=9400}
 *
 * <p>Exposed metrics fall into these groups, all rendered on every scrape:
 *
 * <ul>
 *   <li>Interception events: {@code weavergirl_events_total} (every event by plugin/type, the
 *       denominator for ratios), {@code weavergirl_slow_operations_total}, {@code
 *       weavergirl_error_operations_total} (counters by plugin/type), {@code
 *       weavergirl_operation_duration_ms_sum}/{@code _count} (cumulative duration by plugin) and
 *       {@code weavergirl_iast_findings_total} (IAST findings by sink kind)
 *   <li>Per-interceptor metrics from {@link AgentStatusHolder}: invocations, errors, slow calls,
 *       total callback time and a latency histogram, one series per definition
 *   <li>Agent self-metrics, read from {@link AgentStatusHolder}: transformations, transformation
 *       errors, interceptor invocations, interceptor errors and registered interceptor count
 *   <li>Plugin health from {@link PluginHealthRegistry}: one sample per plugin that reported,
 *       carrying the current status in a label
 *   <li>JVM metrics from {@code java.lang.management}: heap/non-heap memory, threads, classes, GC
 *       count/time and uptime
 *   <li>Business metrics from {@link MetricRegistry}: one series per window snapshot, carrying
 *       count/sum/avg/min/max and p50/p90/p95/p99 as {@code weavergirl_metric_*} gauges with the
 *       original metric name and labels attached
 *   <li>Plugin metrics from {@link MetricSources}: each registered source is collected on this
 *       scrape and its gauges/counters are rendered under the source's own names, with failures
 *       counted in {@code weavergirl_metric_source_errors_total}
 * </ul>
 *
 * <p>Example output:
 *
 * <pre>
 * # HELP weavergirl_slow_operations_total Total number of slow operations detected
 * # TYPE weavergirl_slow_operations_total counter
 * weavergirl_slow_operations_total{plugin="jdbc",type="slow-query"} 5
 * weavergirl_slow_operations_total{plugin="servlet",type="slow-request"} 2
 * </pre>
 */
public class PrometheusExporter implements InterceptorEventListener {

  private static final String HELP_SLOW =
      "# HELP weavergirl_slow_operations_total Total number of slow operations detected";
  private static final String TYPE_SLOW = "# TYPE weavergirl_slow_operations_total counter";
  private static final String HELP_ERRORS =
      "# HELP weavergirl_error_operations_total Total number of error operations detected";
  private static final String TYPE_ERRORS = "# TYPE weavergirl_error_operations_total counter";
  private static final String HELP_DURATION_SUM =
      "# HELP weavergirl_operation_duration_ms_sum Cumulative operation duration in milliseconds";
  private static final String TYPE_DURATION_SUM =
      "# TYPE weavergirl_operation_duration_ms_sum counter";
  private static final String HELP_DURATION_COUNT =
      "# HELP weavergirl_operation_duration_ms_count Total number of operations tracked";
  private static final String TYPE_DURATION_COUNT =
      "# TYPE weavergirl_operation_duration_ms_count counter";
  private static final String HELP_IAST =
      "# HELP weavergirl_iast_findings_total IAST slice findings by sink kind";
  private static final String TYPE_IAST = "# TYPE weavergirl_iast_findings_total counter";

  // Key: plugin -> type -> counter
  private final ConcurrentMap<String, ConcurrentMap<String, AtomicLong>> eventCounters =
      new ConcurrentHashMap<String, ConcurrentMap<String, AtomicLong>>();
  private final ConcurrentMap<String, ConcurrentMap<String, AtomicLong>> slowCounters =
      new ConcurrentHashMap<String, ConcurrentMap<String, AtomicLong>>();
  private final ConcurrentMap<String, AtomicLong> errorCounters =
      new ConcurrentHashMap<String, AtomicLong>();
  private final ConcurrentMap<String, AtomicLong> durationSum =
      new ConcurrentHashMap<String, AtomicLong>();
  private final ConcurrentMap<String, AtomicLong> durationCount =
      new ConcurrentHashMap<String, AtomicLong>();
  private final ConcurrentMap<String, AtomicLong> iastFindings =
      new ConcurrentHashMap<String, AtomicLong>();

  /** Scrapes in which a plugin's {@link MetricSource#collect} threw, by source name. */
  private final ConcurrentMap<String, AtomicLong> metricSourceErrors =
      new ConcurrentHashMap<String, AtomicLong>();

  private volatile HttpServer server;

  public PrometheusExporter() {}

  /**
   * Start the Prometheus metrics HTTP server.
   *
   * @param port the port to listen on
   * @throws IOException if the server cannot bind
   */
  public void start(int port) throws IOException {
    start(port, null);
  }

  /**
   * Start the Prometheus metrics HTTP server on a specific bind address.
   *
   * @param port the port to listen on
   * @param bindAddress the address to bind, or null for the loopback default
   * @throws IOException if the server cannot bind
   */
  public void start(int port, String bindAddress) throws IOException {
    start(port, bindAddress, 0);
  }

  /**
   * Start the Prometheus metrics HTTP server with an explicit executor ceiling.
   *
   * @param port the port to listen on
   * @param bindAddress the address to bind, or null for the loopback default
   * @param maxThreads the request-thread ceiling, or a value below 1 for the default
   * @throws IOException if the server cannot bind
   */
  public void start(int port, String bindAddress, int maxThreads) throws IOException {
    start(port, bindAddress, maxThreads, null);
  }

  /**
   * Start the Prometheus metrics HTTP server with an optional bearer token.
   *
   * @param port the port to listen on
   * @param bindAddress the address to bind, or null for the loopback default
   * @param maxThreads the request-thread ceiling, or a value below 1 for the default
   * @param authToken the bearer token every scrape must present, or null/empty for none
   * @throws IOException if the server cannot bind
   * @since 1.0.0
   */
  public void start(int port, String bindAddress, int maxThreads, String authToken)
      throws IOException {
    server =
        com.github.cc11001100.weavergirl.api.http.EndpointBinding.create(
            bindAddress, port, maxThreads);
    server.createContext(
        "/metrics",
        com.github.cc11001100.weavergirl.api.http.EndpointBinding.authenticate(
            exchange -> {
              String body = renderMetrics();
              byte[] bytes = body.getBytes("UTF-8");
              exchange
                  .getResponseHeaders()
                  .set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
              exchange.sendResponseHeaders(200, bytes.length);
              try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
              }
            },
            authToken));
    server.start();
  }

  /** Stop the metrics HTTP server. */
  public void stop() {
    if (server != null) {
      server.stop(0);
      server = null;
    }
  }

  @Override
  public void onEvent(InterceptorEvent event) {
    String plugin = event.getPlugin();
    if (plugin == null) plugin = "unknown";
    String type = event.getType();
    if (type == null) type = "unknown";

    // Track every event so dashboards can compute error/slow ratios against a denominator.
    increment(eventCounters, plugin, type);

    // Track slow operations
    if (type.startsWith("slow-")) {
      ConcurrentMap<String, AtomicLong> typeMap = slowCounters.get(plugin);
      if (typeMap == null) {
        typeMap = new ConcurrentHashMap<String, AtomicLong>();
        ConcurrentMap<String, AtomicLong> existing = slowCounters.putIfAbsent(plugin, typeMap);
        if (existing != null) typeMap = existing;
      }
      AtomicLong counter = typeMap.get(type);
      if (counter == null) {
        counter = new AtomicLong(0);
        AtomicLong existing = typeMap.putIfAbsent(type, counter);
        if (existing != null) counter = existing;
      }
      counter.incrementAndGet();
    }

    // Track errors
    if (type.endsWith("-error")) {
      AtomicLong counter = errorCounters.get(plugin);
      if (counter == null) {
        counter = new AtomicLong(0);
        AtomicLong existing = errorCounters.putIfAbsent(plugin, counter);
        if (existing != null) counter = existing;
      }
      counter.incrementAndGet();
    }

    if ("iast-finding".equals(type)) {
      String sink = event.getAttributes().get("sink");
      if (sink == null || sink.isEmpty()) {
        sink = "unknown";
      }
      AtomicLong counter = iastFindings.get(sink);
      if (counter == null) {
        counter = new AtomicLong(0);
        AtomicLong existing = iastFindings.putIfAbsent(sink, counter);
        if (existing != null) {
          counter = existing;
        }
      }
      counter.incrementAndGet();
    }

    // Track duration
    long duration = event.getDurationMs();
    if (duration > 0) {
      AtomicLong sum = durationSum.get(plugin);
      if (sum == null) {
        sum = new AtomicLong(0);
        AtomicLong existing = durationSum.putIfAbsent(plugin, sum);
        if (existing != null) sum = existing;
      }
      sum.addAndGet(duration);

      AtomicLong count = durationCount.get(plugin);
      if (count == null) {
        count = new AtomicLong(0);
        AtomicLong existing = durationCount.putIfAbsent(plugin, count);
        if (existing != null) count = existing;
      }
      count.incrementAndGet();
    }
  }

  private void increment(
      ConcurrentMap<String, ConcurrentMap<String, AtomicLong>> counters,
      String plugin,
      String type) {
    ConcurrentMap<String, AtomicLong> typeMap = counters.get(plugin);
    if (typeMap == null) {
      typeMap = new ConcurrentHashMap<String, AtomicLong>();
      ConcurrentMap<String, AtomicLong> existing = counters.putIfAbsent(plugin, typeMap);
      if (existing != null) typeMap = existing;
    }
    AtomicLong counter = typeMap.get(type);
    if (counter == null) {
      counter = new AtomicLong(0);
      AtomicLong existing = typeMap.putIfAbsent(type, counter);
      if (existing != null) counter = existing;
    }
    counter.incrementAndGet();
  }

  /** Render all metrics in Prometheus text exposition format. */
  String renderMetrics() {
    StringBuilder sb = new StringBuilder();

    // All intercepted events, by plugin and event type.
    sb.append("# HELP weavergirl_events_total Interceptor events delivered, by plugin and type\n");
    sb.append("# TYPE weavergirl_events_total counter\n");
    for (ConcurrentMap.Entry<String, ConcurrentMap<String, AtomicLong>> pluginEntry :
        eventCounters.entrySet()) {
      for (ConcurrentMap.Entry<String, AtomicLong> typeEntry : pluginEntry.getValue().entrySet()) {
        sb.append("weavergirl_events_total{plugin=\"")
            .append(escape(pluginEntry.getKey()))
            .append("\",type=\"")
            .append(escape(typeEntry.getKey()))
            .append("\"} ")
            .append(typeEntry.getValue().get())
            .append("\n");
      }
    }
    sb.append("\n");

    // Slow operations
    sb.append(HELP_SLOW).append("\n");
    sb.append(TYPE_SLOW).append("\n");
    for (ConcurrentMap.Entry<String, ConcurrentMap<String, AtomicLong>> pluginEntry :
        slowCounters.entrySet()) {
      for (ConcurrentMap.Entry<String, AtomicLong> typeEntry : pluginEntry.getValue().entrySet()) {
        sb.append("weavergirl_slow_operations_total{plugin=\"")
            .append(escape(pluginEntry.getKey()))
            .append("\",type=\"")
            .append(escape(typeEntry.getKey()))
            .append("\"} ")
            .append(typeEntry.getValue().get())
            .append("\n");
      }
    }
    sb.append("\n");

    // Error operations
    sb.append(HELP_ERRORS).append("\n");
    sb.append(TYPE_ERRORS).append("\n");
    for (ConcurrentMap.Entry<String, AtomicLong> entry : errorCounters.entrySet()) {
      sb.append("weavergirl_error_operations_total{plugin=\"")
          .append(escape(entry.getKey()))
          .append("\"} ")
          .append(entry.getValue().get())
          .append("\n");
    }
    sb.append("\n");

    // Duration sum
    sb.append(HELP_DURATION_SUM).append("\n");
    sb.append(TYPE_DURATION_SUM).append("\n");
    for (ConcurrentMap.Entry<String, AtomicLong> entry : durationSum.entrySet()) {
      sb.append("weavergirl_operation_duration_ms_sum{plugin=\"")
          .append(escape(entry.getKey()))
          .append("\"} ")
          .append(entry.getValue().get())
          .append("\n");
    }
    sb.append("\n");

    // Duration count
    sb.append(HELP_DURATION_COUNT).append("\n");
    sb.append(TYPE_DURATION_COUNT).append("\n");
    for (ConcurrentMap.Entry<String, AtomicLong> entry : durationCount.entrySet()) {
      sb.append("weavergirl_operation_duration_ms_count{plugin=\"")
          .append(escape(entry.getKey()))
          .append("\"} ")
          .append(entry.getValue().get())
          .append("\n");
    }
    sb.append("\n");

    if (!iastFindings.isEmpty()) {
      sb.append(HELP_IAST).append("\n");
      sb.append(TYPE_IAST).append("\n");
      for (ConcurrentMap.Entry<String, AtomicLong> entry : iastFindings.entrySet()) {
        sb.append("weavergirl_iast_findings_total{sink=\"")
            .append(escape(entry.getKey()))
            .append("\"} ")
            .append(entry.getValue().get())
            .append("\n");
      }
      sb.append("\n");
    }

    appendInterceptorMetrics(sb);
    appendAgentMetrics(sb);
    appendTracingMetrics(sb);
    appendHealthCheckMetrics(sb);
    appendNeverHitMetrics(sb);
    appendPluginHealthMetrics(sb);
    appendPluginPerformanceMetrics(sb);
    appendExtensionPerformanceMetrics(sb);
    appendPluginStateMetrics(sb);
    appendCircuitBreakerMetrics(sb);
    appendSpanProcessorMetrics(sb);
    appendSamplingStrategyMetrics(sb);
    appendSpanSinkMetrics(sb);
    appendJvmMetrics(sb);
    appendRegistryMetrics(sb);
    // After collection, so this scrape's governance decisions are already counted.
    appendMetricSources(sb);
    appendMetricProcessorMetrics(sb);
    appendEventTransformerMetrics(sb);

    return sb.toString();
  }

  /**
   * The zero-hit watchdog's reports: how many definitions were reported and which ones.
   *
   * <p>A definition that is registered and never fires is invisible in every other series — its
   * invocation counter simply stays at zero, which looks the same as a hook the application has not
   * reached yet. These series make the difference observable: {@code
   * weavergirl_hook_never_hit_reports_total} is cumulative, and one {@code
   * weavergirl_hook_never_hit} gauge per reported definition carries the quiet window, so an
   * operator can alert on "anything never hit" or on a specific definition. The set is bounded by
   * the number of registered definitions.
   */
  private void appendNeverHitMetrics(StringBuilder sb) {
    List<NeverHitRegistry.Entry> entries;
    long reports;
    try {
      entries = NeverHitRegistry.entries();
      reports = NeverHitRegistry.reportCount();
    } catch (RuntimeException e) {
      return;
    }
    sb.append(
        "# HELP weavergirl_hook_never_hit_reports_total Hook definitions reported as registered"
            + " but never invoked\n");
    sb.append("# TYPE weavergirl_hook_never_hit_reports_total counter\n");
    sb.append("weavergirl_hook_never_hit_reports_total ").append(reports).append("\n");
    if (entries.isEmpty()) {
      return;
    }
    sb.append(
        "# HELP weavergirl_hook_never_hit Seconds a registered hook definition has run with zero"
            + " invocations (reported ones only)\n");
    sb.append("# TYPE weavergirl_hook_never_hit gauge\n");
    for (NeverHitRegistry.Entry entry : entries) {
      sb.append("weavergirl_hook_never_hit{interceptor=\"")
          .append(escape(entry.definitionName()))
          .append("\"} ")
          .append(entry.quietSeconds())
          .append("\n");
    }
  }

  /**
   * Per-interceptor counters from {@link AgentStatusView}: how often each woven hook point ran, how
   * often its callback threw, how much time it spent and how many calls were slow.
   *
   * <p>The number of series is bounded by the number of registered definitions, so this is safe to
   * render on every scrape. A view that keeps no histogram contributes only the counters.
   */
  private void appendInterceptorMetrics(StringBuilder sb) {
    AgentStatusView status;
    try {
      status = AgentStatusHolder.get();
    } catch (RuntimeException e) {
      return;
    }
    if (status == null) {
      return;
    }
    Map<String, ? extends InterceptorMetricsView> metrics;
    try {
      metrics = status.getInterceptorMetrics();
    } catch (RuntimeException e) {
      return;
    }
    if (metrics == null || metrics.isEmpty()) {
      return;
    }

    List<String> names = new ArrayList<String>(metrics.keySet());
    Collections.sort(names);

    sb.append(
        "# HELP weavergirl_interceptor_invocations_total Interceptor callbacks invoked, by"
            + " definition\n");
    sb.append("# TYPE weavergirl_interceptor_invocations_total counter\n");
    for (String name : names) {
      InterceptorMetricsView view = metrics.get(name);
      if (view == null) {
        continue;
      }
      sb.append("weavergirl_interceptor_invocations_total{interceptor=\"")
          .append(escape(name))
          .append("\"} ")
          .append(view.getInvocations())
          .append("\n");
    }

    sb.append(
        "# HELP weavergirl_interceptor_errors_total Interceptor callbacks that threw, by"
            + " definition\n");
    sb.append("# TYPE weavergirl_interceptor_errors_total counter\n");
    for (String name : names) {
      InterceptorMetricsView view = metrics.get(name);
      if (view == null) {
        continue;
      }
      sb.append("weavergirl_interceptor_errors_total{interceptor=\"")
          .append(escape(name))
          .append("\"} ")
          .append(view.getErrors())
          .append("\n");
    }

    sb.append(
        "# HELP weavergirl_interceptor_slow_calls_total Interceptor callbacks above the slow-hook"
            + " threshold\n");
    sb.append("# TYPE weavergirl_interceptor_slow_calls_total counter\n");
    for (String name : names) {
      InterceptorMetricsView view = metrics.get(name);
      if (view == null) {
        continue;
      }
      sb.append("weavergirl_interceptor_slow_calls_total{interceptor=\"")
          .append(escape(name))
          .append("\"} ")
          .append(view.getSlowCalls())
          .append("\n");
    }

    sb.append(
        "# HELP weavergirl_interceptor_duration_seconds_total Time spent inside interceptor"
            + " callbacks\n");
    sb.append("# TYPE weavergirl_interceptor_duration_seconds_total counter\n");
    for (String name : names) {
      InterceptorMetricsView view = metrics.get(name);
      if (view == null) {
        continue;
      }
      sb.append("weavergirl_interceptor_duration_seconds_total{interceptor=\"")
          .append(escape(name))
          .append("\"} ")
          .append(formatNumber(view.getTotalNanos() / 1_000_000_000.0))
          .append("\n");
    }

    if (hasLatencyHistogram(metrics)) {
      sb.append(
          "# HELP weavergirl_interceptor_duration_seconds Callback latency distribution, by"
              + " definition\n");
      sb.append("# TYPE weavergirl_interceptor_duration_seconds histogram\n");
      for (String name : names) {
        InterceptorMetricsView view = metrics.get(name);
        if (view == null) {
          continue;
        }
        appendLatencyHistogram(sb, name, view);
      }
    }
    sb.append("\n");
  }

  private static boolean hasLatencyHistogram(
      Map<String, ? extends InterceptorMetricsView> metrics) {
    for (InterceptorMetricsView view : metrics.values()) {
      if (view != null && view.getLatencyBucketBoundsNanos().length > 0) {
        return true;
      }
    }
    return false;
  }

  private static void appendLatencyHistogram(
      StringBuilder sb, String name, InterceptorMetricsView view) {
    long[] bounds = view.getLatencyBucketBoundsNanos();
    long[] counts = view.getLatencyBucketCounts();
    if (bounds.length == 0 || bounds.length != counts.length) {
      return;
    }
    long cumulative = 0;
    for (int i = 0; i < bounds.length; i++) {
      cumulative += counts[i];
      String le =
          bounds[i] == Long.MAX_VALUE
              ? "+Inf"
              : formatNumber(bounds[i] / 1_000_000_000.0);
      sb.append("weavergirl_interceptor_duration_seconds_bucket{interceptor=\"")
          .append(escape(name))
          .append("\",le=\"")
          .append(le)
          .append("\"} ")
          .append(cumulative)
          .append("\n");
    }
    sb.append("weavergirl_interceptor_duration_seconds_sum{interceptor=\"")
        .append(escape(name))
        .append("\"} ")
        .append(formatNumber(view.getTotalNanos() / 1_000_000_000.0))
        .append("\n");
    sb.append("weavergirl_interceptor_duration_seconds_count{interceptor=\"")
        .append(escape(name))
        .append("\"} ")
        .append(view.getInvocations())
        .append("\n");
  }

  /**
   * Metrics plugins contribute through {@link MetricSources}, read on this scrape.
   *
   * <p>Each source is collected in isolation; one that throws is counted in {@code
   * weavergirl_metric_source_errors_total} and the rest still render. Names in the {@code
   * weavergirl_} namespace belong to the agent and are skipped, and a name claimed by an earlier
   * source wins over a later duplicate. Output is sorted so a scrape is stable.
   */
  private void appendMetricSources(StringBuilder sb) {
    List<MetricSource> sources;
    try {
      sources = MetricSources.getSources();
    } catch (RuntimeException e) {
      return;
    }
    if (sources.isEmpty() && metricSourceErrors.isEmpty()) {
      return;
    }

    List<MetricSource> ordered = new ArrayList<MetricSource>(sources);
    Collections.sort(
        ordered,
        new Comparator<MetricSource>() {
          @Override
          public int compare(MetricSource a, MetricSource b) {
            return sourceName(a).compareTo(sourceName(b));
          }
        });

    Map<String, MetricFamily> families = new LinkedHashMap<String, MetricFamily>();
    for (MetricSource source : ordered) {
      String name = sourceName(source);
      long start = System.nanoTime();
      try {
        source.collect(new RecordingCollector(families));
        ExtensionPerformanceTracker.record(
            ExtensionPerformanceTracker.KIND_METRIC_SOURCE,
            name,
            System.nanoTime() - start,
            false);
      } catch (RuntimeException e) {
        ExtensionPerformanceTracker.record(
            ExtensionPerformanceTracker.KIND_METRIC_SOURCE,
            name,
            System.nanoTime() - start,
            true);
        AtomicLong errors = metricSourceErrors.get(name);
        if (errors == null) {
          AtomicLong created = new AtomicLong();
          AtomicLong existing = metricSourceErrors.putIfAbsent(name, created);
          errors = existing != null ? existing : created;
        }
        errors.incrementAndGet();
      }
    }

    for (MetricFamily family : families.values()) {
      sb.append("# HELP ").append(family.name).append(" ").append(escapeHelp(family.help)).append("\n");
      sb.append("# TYPE ").append(family.name).append(" ").append(family.type).append("\n");
      if (family.isHistogram()) {
        appendHistogramFamily(sb, family);
      } else {
        List<String> labelBlocks = new ArrayList<String>(family.series.keySet());
        Collections.sort(labelBlocks);
        for (String labelBlock : labelBlocks) {
          sb.append(family.name).append(labelBlock).append(" ")
              .append(formatNumber(family.series.get(labelBlock))).append("\n");
        }
      }
      sb.append("\n");
    }

    if (!metricSourceErrors.isEmpty()) {
      sb.append(
          "# HELP weavergirl_metric_source_errors_total MetricSource collections that threw\n");
      sb.append("# TYPE weavergirl_metric_source_errors_total counter\n");
      List<String> errorNames = new ArrayList<String>(metricSourceErrors.keySet());
      Collections.sort(errorNames);
      for (String name : errorNames) {
        sb.append("weavergirl_metric_source_errors_total{source=\"")
            .append(escape(name))
            .append("\"} ")
            .append(metricSourceErrors.get(name).get())
            .append("\n");
      }
      sb.append("\n");
    }
  }

  private static String sourceName(MetricSource source) {
    String name = source.name();
    return name == null || name.trim().isEmpty() ? "unknown" : name.trim();
  }

  /** Render one histogram family: every `_bucket` (with the implicit +Inf), `_sum`, `_count`. */
  private static void appendHistogramFamily(StringBuilder sb, MetricFamily family) {
    List<String> labelBlocks = new ArrayList<String>(family.histograms.keySet());
    Collections.sort(labelBlocks);
    for (String labelBlock : labelBlocks) {
      HistogramSample sample = family.histograms.get(labelBlock);
      for (int i = 0; i < sample.upperBounds.length; i++) {
        sb.append(family.name).append("_bucket")
            .append(withLabel(labelBlock, "le", formatNumber(sample.upperBounds[i])))
            .append(" ").append(sample.cumulativeCounts[i]).append("\n");
      }
      long total =
          sample.cumulativeCounts.length == 0
              ? 0
              : sample.cumulativeCounts[sample.cumulativeCounts.length - 1];
      sb.append(family.name).append("_bucket")
          .append(withLabel(labelBlock, "le", "+Inf"))
          .append(" ").append(total).append("\n");
      sb.append(family.name).append("_sum").append(labelBlock).append(" ")
          .append(formatNumber(sample.sum)).append("\n");
      sb.append(family.name).append("_count").append(labelBlock).append(" ")
          .append(total).append("\n");
    }
  }

  /**
   * Add one label to an already-rendered label block, producing {@code {a="b",le="0.01"}} or
   * {@code {le="+Inf"}}.
   */
  private static String withLabel(String labelBlock, String name, String value) {
    StringBuilder block = new StringBuilder();
    if (labelBlock == null || labelBlock.isEmpty()) {
      block.append("{");
    } else {
      block.append(labelBlock, 0, labelBlock.length() - 1).append(",");
    }
    return block.append(name)
        .append("=\"")
        .append(escapeLabelValue(value))
        .append("\"}")
        .toString();
  }

  /** One metric family collected from plugin sources during this scrape. */
  private static final class MetricFamily {
    final String name;
    final String type;
    final Map<String, Double> series = new LinkedHashMap<String, Double>();
    final Map<String, HistogramSample> histograms = new LinkedHashMap<String, HistogramSample>();
    String help = "";

    MetricFamily(String name, String help, String type) {
      this.name = name;
      this.type = type;
      if (help != null) {
        this.help = help;
      }
    }

    boolean isHistogram() {
      return "histogram".equals(type);
    }
  }

  /** One label set's histogram snapshot, copied so a source cannot mutate it after reporting. */
  private static final class HistogramSample {
    final double[] upperBounds;
    final long[] cumulativeCounts;
    final double sum;

    HistogramSample(double[] upperBounds, long[] cumulativeCounts, double sum) {
      this.upperBounds = upperBounds.clone();
      this.cumulativeCounts = cumulativeCounts.clone();
      this.sum = sum;
    }
  }

  /** Collects one source's samples into families, enforcing name and label rules. */
  private static final class RecordingCollector implements MetricCollector {
    private final Map<String, MetricFamily> families;

    RecordingCollector(Map<String, MetricFamily> families) {
      this.families = families;
    }

    @Override
    public void gauge(String name, String help, double value) {
      govern(MetricPoint.gauge(name, help, null, value));
    }

    @Override
    public void gauge(
        String name, String help, Map<String, String> labels, double value) {
      govern(MetricPoint.gauge(name, help, labels, value));
    }

    @Override
    public void counter(String name, String help, double value) {
      govern(MetricPoint.counter(name, help, null, value));
    }

    @Override
    public void counter(
        String name, String help, Map<String, String> labels, double value) {
      govern(MetricPoint.counter(name, help, labels, value));
    }

    @Override
    public void histogram(
        String name, String help, double[] upperBounds, long[] cumulativeCounts, double sum) {
      govern(MetricPoint.histogram(name, help, null, upperBounds, cumulativeCounts, sum));
    }

    @Override
    public void histogram(
        String name,
        String help,
        Map<String, String> labels,
        double[] upperBounds,
        long[] cumulativeCounts,
        double sum) {
      govern(MetricPoint.histogram(name, help, labels, upperBounds, cumulativeCounts, sum));
    }

    /**
     * Run the {@link MetricProcessors} chain over one sample, then record whatever it returned.
     *
     * <p>Governance is before name sanitization so a processor sees the name its source reported and
     * can rename a series; whatever it returns is still sanitized and namespace-checked here.
     */
    private void govern(MetricPoint point) {
      MetricPoint governed = MetricProcessors.apply(point);
      if (governed == null) {
        return;
      }
      if (governed.isHistogram()) {
        recordHistogram(governed);
      } else {
        record(
            governed.name(),
            governed.help(),
            governed.type() == MetricPoint.Type.COUNTER ? "counter" : "gauge",
            governed.labels(),
            governed.value());
      }
    }

    private void recordHistogram(MetricPoint point) {
      String name = point.name();
      String help = point.help();
      double[] upperBounds = point.upperBounds();
      long[] cumulativeCounts = point.cumulativeCounts();
      double sum = point.sum();
      String metricName = sanitizeMetricName(name);
      if (metricName == null || metricName.startsWith("weavergirl_")) {
        return;
      }
      if (!isRenderableHistogram(upperBounds, cumulativeCounts)) {
        return;
      }
      MetricFamily family = families.get(metricName);
      if (family == null) {
        family = new MetricFamily(metricName, help, "histogram");
        families.put(metricName, family);
      } else if (!family.isHistogram()) {
        // Same name, different type: keep the first and drop the conflict.
        return;
      } else if (family.help.isEmpty() && help != null && !help.isEmpty()) {
        family.help = help;
      }
      String labelBlock = renderLabelBlock(withoutLe(point.labels()));
      if (!family.histograms.containsKey(labelBlock)) {
        family.histograms.put(labelBlock, new HistogramSample(upperBounds, cumulativeCounts, sum));
      }
    }

    /**
     * A histogram is only rendered when its arrays describe a valid cumulative distribution; a
     * malformed one would make Prometheus reject the whole scrape.
     */
    private static boolean isRenderableHistogram(double[] upperBounds, long[] cumulativeCounts) {
      if (upperBounds == null || cumulativeCounts == null) {
        return false;
      }
      if (upperBounds.length != cumulativeCounts.length) {
        return false;
      }
      for (int i = 0; i < upperBounds.length; i++) {
        double bound = upperBounds[i];
        if (Double.isNaN(bound) || Double.isInfinite(bound)) {
          return false;
        }
        if (i > 0 && bound <= upperBounds[i - 1]) {
          return false;
        }
        if (cumulativeCounts[i] < 0) {
          return false;
        }
        if (i > 0 && cumulativeCounts[i] < cumulativeCounts[i - 1]) {
          return false;
        }
      }
      return true;
    }

    /** Drop any user-supplied {@code le} label; the bucket bound owns that name. */
    private static Map<String, String> withoutLe(Map<String, String> labels) {
      if (labels == null || labels.isEmpty()) {
        return labels;
      }
      List<String> offending = new ArrayList<String>();
      for (String key : labels.keySet()) {
        if (key != null && "le".equals(sanitizeLabelName(key))) {
          offending.add(key);
        }
      }
      if (offending.isEmpty()) {
        return labels;
      }
      Map<String, String> copy = new LinkedHashMap<String, String>(labels);
      for (String key : offending) {
        copy.remove(key);
      }
      return copy;
    }

    private void record(
        String name, String help, String type, Map<String, String> labels, double value) {
      String metricName = sanitizeMetricName(name);
      if (metricName == null || metricName.startsWith("weavergirl_")) {
        return;
      }
      MetricFamily family = families.get(metricName);
      if (family == null) {
        family = new MetricFamily(metricName, help, type);
        families.put(metricName, family);
      } else if (!family.type.equals(type)) {
        // Same name, different type: keep the first and drop the conflict rather than emit an
        // exposition Prometheus will reject.
        return;
      } else if (family.help.isEmpty() && help != null && !help.isEmpty()) {
        family.help = help;
      }
      String labelBlock = renderLabelBlock(labels);
      if (!family.series.containsKey(labelBlock)) {
        family.series.put(labelBlock, value);
      }
    }
  }

  /**
   * Prometheus metric-name grammar: {@code [a-zA-Z_:][a-zA-Z0-9_:]*}. Invalid characters become
   * {@code _}; a null or blank name is dropped.
   */
  static String sanitizeMetricName(String name) {
    if (name == null) {
      return null;
    }
    String trimmed = name.trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    StringBuilder out = new StringBuilder(trimmed.length());
    for (int i = 0; i < trimmed.length(); i++) {
      char c = trimmed.charAt(i);
      boolean valid =
          (c >= 'a' && c <= 'z')
              || (c >= 'A' && c <= 'Z')
              || c == '_'
              || c == ':'
              || (i > 0 && c >= '0' && c <= '9');
      out.append(valid ? c : '_');
    }
    return out.toString();
  }

  /** Render a sorted, escaped label block such as {@code {route="/a",status="200"}}. */
  private static String renderLabelBlock(Map<String, String> labels) {
    if (labels == null || labels.isEmpty()) {
      return "";
    }
    TreeMap<String, String> sorted = new TreeMap<String, String>();
    for (Map.Entry<String, String> entry : labels.entrySet()) {
      if (entry.getKey() == null || entry.getValue() == null) {
        continue;
      }
      String labelName = sanitizeLabelName(entry.getKey());
      if ("__name__".equals(labelName)) {
        continue;
      }
      sorted.put(labelName, entry.getValue());
    }
    if (sorted.isEmpty()) {
      return "";
    }
    StringBuilder block = new StringBuilder("{");
    boolean first = true;
    for (Map.Entry<String, String> entry : sorted.entrySet()) {
      if (!first) {
        block.append(",");
      }
      block.append(entry.getKey()).append("=\"")
          .append(escapeLabelValue(entry.getValue())).append("\"");
      first = false;
    }
    return block.append("}").toString();
  }

  /** Escape a label value: backslash, double quote and newline. */
  private static String escapeLabelValue(String value) {
    if (value == null) {
      return "";
    }
    return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
  }

  /** Escape HELP text: backslash and newline. */
  private static String escapeHelp(String help) {
    if (help == null) {
      return "";
    }
    return help.replace("\\", "\\\\").replace("\n", "\\n");
  }

  /**
   * The agent's own counters, published by the engine through {@link AgentStatusHolder}.
   *
   * <p>Absent (no engine installed, e.g. when the plugin is used standalone) means no series, not
   * zero-valued ones — a scrape must never claim the agent is running when it isn't.
   */
  private void appendAgentMetrics(StringBuilder sb) {
    AgentStatusView status;
    try {
      status = AgentStatusHolder.get();
    } catch (RuntimeException e) {
      return;
    }
    if (status == null) {
      return;
    }
    try {
      sb.append("# HELP weavergirl_agent_transformations_total Classes transformed by the agent\n");
      sb.append("# TYPE weavergirl_agent_transformations_total counter\n");
      sb.append("weavergirl_agent_transformations_total ")
          .append(status.getTransformationCount())
          .append("\n");
      sb.append(
          "# HELP weavergirl_agent_transformation_errors_total Class transformations that failed\n");
      sb.append("# TYPE weavergirl_agent_transformation_errors_total counter\n");
      sb.append("weavergirl_agent_transformation_errors_total ")
          .append(status.getTransformationErrorCount())
          .append("\n");
      sb.append(
          "# HELP weavergirl_agent_interceptor_invocations_total Interceptor advice invocations\n");
      sb.append("# TYPE weavergirl_agent_interceptor_invocations_total counter\n");
      sb.append("weavergirl_agent_interceptor_invocations_total ")
          .append(status.getInterceptorInvocationCount())
          .append("\n");
      sb.append(
          "# HELP weavergirl_agent_interceptor_errors_total Interceptor advice invocations that"
              + " threw\n");
      sb.append("# TYPE weavergirl_agent_interceptor_errors_total counter\n");
      sb.append("weavergirl_agent_interceptor_errors_total ")
          .append(status.getInterceptorErrorCount())
          .append("\n");
      sb.append(
          "# HELP weavergirl_agent_registered_interceptors Registered interceptor definitions\n");
      sb.append("# TYPE weavergirl_agent_registered_interceptors gauge\n");
      sb.append("weavergirl_agent_registered_interceptors ")
          .append(status.getRegisteredInterceptorCount())
          .append("\n\n");
    } catch (RuntimeException e) {
      // A misbehaving status view must not take the whole scrape down.
    }
  }

  /**
   * The tracing pipeline's own counters from {@link TracingMetrics}.
   *
   * <p>Until these existed, a drop inside the {@code SpanProcessor} chain, a sampling decision, or
   * an application that simply stopped tracing were indistinguishable — nothing counted spans. The
   * drop ratio is computed at scrape time, so a rising {@code weavergirl_spans_drop_ratio} means
   * governance is discarding a growing share of completed spans.
   */
  private void appendTracingMetrics(StringBuilder sb) {
    long started = TracingMetrics.getStarted();
    long ended = TracingMetrics.getEnded();
    long published = TracingMetrics.getPublished();
    long dropped = TracingMetrics.getDropped();
    if (started == 0 && ended == 0) {
      return;
    }
    sb.append("# HELP weavergirl_spans_started_total Spans started by the tracer\n");
    sb.append("# TYPE weavergirl_spans_started_total counter\n");
    sb.append("weavergirl_spans_started_total ").append(started).append("\n");
    sb.append("# HELP weavergirl_spans_ended_total Spans completed by the tracer\n");
    sb.append("# TYPE weavergirl_spans_ended_total counter\n");
    sb.append("weavergirl_spans_ended_total ").append(ended).append("\n");
    sb.append("# HELP weavergirl_spans_published_total Completed spans delivered to consumers\n");
    sb.append("# TYPE weavergirl_spans_published_total counter\n");
    sb.append("weavergirl_spans_published_total ").append(published).append("\n");
    sb.append("# HELP weavergirl_spans_dropped_total Completed spans dropped by governance\n");
    sb.append("# TYPE weavergirl_spans_dropped_total counter\n");
    sb.append("weavergirl_spans_dropped_total ").append(dropped).append("\n");
    if (ended > 0) {
      sb.append("# HELP weavergirl_spans_drop_ratio Share of completed spans governance dropped\n");
      sb.append("# TYPE weavergirl_spans_drop_ratio gauge\n");
      sb.append("weavergirl_spans_drop_ratio ")
          .append(String.format("%.4f", (double) dropped / ended))
          .append("\n");
    }
    sb.append("\n");
  }

  /**
   * Plugin-reported health from {@link PluginHealthRegistry}.
   *
   * <p>Every sample is 1 and the current status is a label, so an alert reads
   * {@code weavergirl_plugin_health{status!="healthy"} == 1}. Plugins that never report are simply
   * absent; a fake "unknown" series would be worse than no series.
   */
  private void appendPluginHealthMetrics(StringBuilder sb) {
    Map<String, PluginHealth> health;
    try {
      health = PluginHealthRegistry.getAllHealth();
    } catch (RuntimeException e) {
      return;
    }
    if (health == null || health.isEmpty()) {
      return;
    }

    List<String> names = new ArrayList<String>(health.keySet());
    Collections.sort(names);

    sb.append("# HELP weavergirl_plugin_health Plugin health as last reported, 1 per status\n");
    sb.append("# TYPE weavergirl_plugin_health gauge\n");
    for (String name : names) {
      PluginHealth plugin = health.get(name);
      if (plugin == null) {
        continue;
      }
      String status =
          plugin.getStatus() == null
              ? "unknown"
              : plugin.getStatus().name().toLowerCase(java.util.Locale.ROOT);
      sb.append("weavergirl_plugin_health{plugin=\"")
          .append(escape(name))
          .append("\",status=\"")
          .append(status)
          .append("\"} 1\n");
    }

    sb.append(
        "# HELP weavergirl_plugin_health_timestamp_seconds Unix time of the last health report\n");
    sb.append("# TYPE weavergirl_plugin_health_timestamp_seconds gauge\n");
    for (String name : names) {
      PluginHealth plugin = health.get(name);
      if (plugin == null) {
        continue;
      }
      sb.append("weavergirl_plugin_health_timestamp_seconds{plugin=\"")
          .append(escape(name))
          .append("\"} ")
          .append(formatNumber(plugin.getCheckTimestamp() / 1000.0))
          .append("\n");
    }
    sb.append("\n");
  }

  /**
   * Circuit-breaker state per interceptor definition, from
   * {@link com.github.cc11001100.weavergirl.api.circuit.CircuitBreakerRegistry}.
   *
   * <p>A breaker trips when its interceptor throws {@code failureThreshold} times in a row or stays
   * slow for {@code slowConsecutiveLimit} calls, and it skips the callback until the cooldown
   * expires. An OPEN breaker is therefore a hook that has silently stopped running: alert on
   * {@code weavergirl_circuit_breaker_open == 1} rather than waiting for the errors to show up in
   * the host's own logs. Nothing is rendered when no engine is installed, matching the other
   * agent-sourced families.
   */
  private void appendCircuitBreakerMetrics(StringBuilder sb) {
    java.util.List<? extends com.github.cc11001100.weavergirl.api.circuit.CircuitBreakerView>
        breakers;
    try {
      breakers = com.github.cc11001100.weavergirl.api.circuit.CircuitBreakerRegistry.snapshots();
    } catch (RuntimeException e) {
      return;
    }
    if (breakers == null || breakers.isEmpty()) {
      return;
    }

    java.util.List<com.github.cc11001100.weavergirl.api.circuit.CircuitBreakerView> sorted =
        new ArrayList<com.github.cc11001100.weavergirl.api.circuit.CircuitBreakerView>(breakers);
    Collections.sort(
        sorted,
        new java.util.Comparator<com.github.cc11001100.weavergirl.api.circuit.CircuitBreakerView>() {
          public int compare(
              com.github.cc11001100.weavergirl.api.circuit.CircuitBreakerView left,
              com.github.cc11001100.weavergirl.api.circuit.CircuitBreakerView right) {
            return left.getInterceptorName().compareTo(right.getInterceptorName());
          }
        });

    sb.append("# HELP weavergirl_circuit_breaker_open Whether the interceptor is skipped, 1 = open\n");
    sb.append("# TYPE weavergirl_circuit_breaker_open gauge\n");
    for (com.github.cc11001100.weavergirl.api.circuit.CircuitBreakerView breaker : sorted) {
      sb.append("weavergirl_circuit_breaker_open{interceptor=\"")
          .append(escape(breaker.getInterceptorName()))
          .append("\"} ")
          .append(breaker.isOpen() ? 1 : 0)
          .append("\n");
    }

    sb.append(
        "# HELP weavergirl_circuit_breaker_consecutive_failures Failures since the last success\n");
    sb.append("# TYPE weavergirl_circuit_breaker_consecutive_failures gauge\n");
    for (com.github.cc11001100.weavergirl.api.circuit.CircuitBreakerView breaker : sorted) {
      sb.append("weavergirl_circuit_breaker_consecutive_failures{interceptor=\"")
          .append(escape(breaker.getInterceptorName()))
          .append("\"} ")
          .append(breaker.getConsecutiveFailures())
          .append("\n");
    }

    sb.append("# HELP weavergirl_circuit_breaker_consecutive_slow Slow calls since the last fast one\n");
    sb.append("# TYPE weavergirl_circuit_breaker_consecutive_slow gauge\n");
    for (com.github.cc11001100.weavergirl.api.circuit.CircuitBreakerView breaker : sorted) {
      sb.append("weavergirl_circuit_breaker_consecutive_slow{interceptor=\"")
          .append(escape(breaker.getInterceptorName()))
          .append("\"} ")
          .append(breaker.getConsecutiveSlow())
          .append("\n");
    }

    sb.append("# HELP weavergirl_circuit_breaker_trips_total Times the breaker tripped OPEN\n");
    sb.append("# TYPE weavergirl_circuit_breaker_trips_total counter\n");
    for (com.github.cc11001100.weavergirl.api.circuit.CircuitBreakerView breaker : sorted) {
      sb.append("weavergirl_circuit_breaker_trips_total{interceptor=\"")
          .append(escape(breaker.getInterceptorName()))
          .append("\"} ")
          .append(breaker.getTimesTripped())
          .append("\n");
    }
    sb.append("\n");
  }

  /**
   * Plugin performance metrics from {@link PluginPerformanceTracker}.
   *
   * <p>Includes invocation count, error count, error rate, and average duration per plugin.
   */
  private void appendPluginPerformanceMetrics(StringBuilder sb) {
    java.util.Map<String, PluginPerformanceTracker.PluginMetricsSnapshot> metrics;
    try {
      metrics = PluginPerformanceTracker.getAllMetrics();
    } catch (RuntimeException e) {
      return;
    }
    if (metrics == null || metrics.isEmpty()) {
      return;
    }

    List<String> names = new ArrayList<String>(metrics.keySet());
    Collections.sort(names);

    sb.append("# HELP weavergirl_plugin_invocations_total Total interceptor invocations per plugin\n");
    sb.append("# TYPE weavergirl_plugin_invocations_total counter\n");
    for (String name : names) {
      PluginPerformanceTracker.PluginMetricsSnapshot m = metrics.get(name);
      if (m == null) continue;
      sb.append("weavergirl_plugin_invocations_total{plugin=\"")
          .append(escape(name))
          .append("\"} ")
          .append(m.getInvocationCount())
          .append("\n");
    }
    sb.append("\n");

    sb.append("# HELP weavergirl_plugin_errors_total Total interceptor errors per plugin\n");
    sb.append("# TYPE weavergirl_plugin_errors_total counter\n");
    for (String name : names) {
      PluginPerformanceTracker.PluginMetricsSnapshot m = metrics.get(name);
      if (m == null) continue;
      sb.append("weavergirl_plugin_errors_total{plugin=\"")
          .append(escape(name))
          .append("\"} ")
          .append(m.getErrorCount())
          .append("\n");
    }
    sb.append("\n");

    sb.append("# HELP weavergirl_plugin_error_rate Error rate per plugin (0.0-1.0)\n");
    sb.append("# TYPE weavergirl_plugin_error_rate gauge\n");
    for (String name : names) {
      PluginPerformanceTracker.PluginMetricsSnapshot m = metrics.get(name);
      if (m == null) continue;
      sb.append("weavergirl_plugin_error_rate{plugin=\"")
          .append(escape(name))
          .append("\"} ")
          .append(String.format("%.4f", m.getErrorRate()))
          .append("\n");
    }
    sb.append("\n");

    sb.append("# HELP weavergirl_plugin_avg_duration_ms Average callback duration per plugin\n");
    sb.append("# TYPE weavergirl_plugin_avg_duration_ms gauge\n");
    for (String name : names) {
      PluginPerformanceTracker.PluginMetricsSnapshot m = metrics.get(name);
      if (m == null) continue;
      sb.append("weavergirl_plugin_avg_duration_ms{plugin=\"")
          .append(escape(name))
          .append("\"} ")
          .append(String.format("%.2f", m.getAvgDurationMs()))
          .append("\n");
    }
    sb.append("\n");
  }

  /**
   * Per-extension call counters and timings from {@link ExtensionPerformanceTracker}.
   *
   * <p>Covers every extension point the agent calls on the application's behalf — span processors,
   * span sinks, metric sources, health checks and tag enrichers. This is the only place a broken or
   * slow extension becomes visible: each one is isolated, so a throwing sink or enricher never
   * fails the application and would otherwise leave no trace.
   *
   * <p>Nothing is emitted until an extension has actually been called, so a deployment with no
   * extensions looks exactly as before.
   */
  private void appendExtensionPerformanceMetrics(StringBuilder sb) {
    List<ExtensionStats> stats;
    try {
      stats = ExtensionPerformanceTracker.getAll();
    } catch (RuntimeException e) {
      return;
    }
    if (stats == null || stats.isEmpty()) {
      return;
    }

    sb.append(
        "# HELP weavergirl_extension_invocations_total Times the agent called an extension\n");
    sb.append("# TYPE weavergirl_extension_invocations_total counter\n");
    for (ExtensionStats stat : stats) {
      sb.append("weavergirl_extension_invocations_total{kind=\"")
          .append(escape(stat.getKind()))
          .append("\",extension=\"")
          .append(escape(stat.getName()))
          .append("\"} ")
          .append(stat.getInvocations())
          .append("\n");
    }

    sb.append("# HELP weavergirl_extension_errors_total Extension calls that threw\n");
    sb.append("# TYPE weavergirl_extension_errors_total counter\n");
    for (ExtensionStats stat : stats) {
      sb.append("weavergirl_extension_errors_total{kind=\"")
          .append(escape(stat.getKind()))
          .append("\",extension=\"")
          .append(escape(stat.getName()))
          .append("\"} ")
          .append(stat.getErrors())
          .append("\n");
    }

    sb.append("# HELP weavergirl_extension_error_rate Share of an extension's calls that threw\n");
    sb.append("# TYPE weavergirl_extension_error_rate gauge\n");
    for (ExtensionStats stat : stats) {
      sb.append("weavergirl_extension_error_rate{kind=\"")
          .append(escape(stat.getKind()))
          .append("\",extension=\"")
          .append(escape(stat.getName()))
          .append("\"} ")
          .append(String.format("%.4f", stat.getErrorRate()))
          .append("\n");
    }

    sb.append("# HELP weavergirl_extension_avg_duration_ms Mean time the agent spent in an extension\n");
    sb.append("# TYPE weavergirl_extension_avg_duration_ms gauge\n");
    for (ExtensionStats stat : stats) {
      sb.append("weavergirl_extension_avg_duration_ms{kind=\"")
          .append(escape(stat.getKind()))
          .append("\",extension=\"")
          .append(escape(stat.getName()))
          .append("\"} ")
          .append(String.format("%.3f", stat.getAvgDurationMs()))
          .append("\n");
    }
    sb.append("\n");
  }

  /**
   * Lifecycle state and interceptor count of every managed plugin, from {@link PluginManager}.
   *
   * <p>State is a label and the sample is always 1, so a disabled or half-initialized plugin is
   * {@code weavergirl_plugin_state{state!="active"} == 1}. Absent when no manager is installed
   * (standalone plugin tests).
   */
  private void appendPluginStateMetrics(StringBuilder sb) {
    PluginManager manager;
    try {
      manager = PluginManager.getInstance();
    } catch (RuntimeException e) {
      return;
    }
    if (manager == null) {
      return;
    }
    List<PluginInfo> plugins;
    try {
      plugins = manager.getAllPluginInfo();
    } catch (RuntimeException e) {
      return;
    }
    if (plugins == null || plugins.isEmpty()) {
      return;
    }

    List<PluginInfo> ordered = new ArrayList<PluginInfo>(plugins);
    Collections.sort(
        ordered,
        new Comparator<PluginInfo>() {
          @Override
          public int compare(PluginInfo a, PluginInfo b) {
            String left = a == null ? "" : a.getName();
            String right = b == null ? "" : b.getName();
            return left.compareTo(right);
          }
        });

    sb.append("# HELP weavergirl_plugin_state Lifecycle state of a managed plugin, 1 per state\n");
    sb.append("# TYPE weavergirl_plugin_state gauge\n");
    for (PluginInfo plugin : ordered) {
      if (plugin == null || plugin.getName() == null) {
        continue;
      }
      String state =
          plugin.getState() == null
              ? "unknown"
              : plugin.getState().name().toLowerCase(java.util.Locale.ROOT);
      sb.append("weavergirl_plugin_state{plugin=\"")
          .append(escape(plugin.getName()))
          .append("\",state=\"")
          .append(state)
          .append("\"} 1\n");
    }

    sb.append("# HELP weavergirl_plugin_interceptors Interceptor definitions registered per plugin\n");
    sb.append("# TYPE weavergirl_plugin_interceptors gauge\n");
    for (PluginInfo plugin : ordered) {
      if (plugin == null || plugin.getName() == null) {
        continue;
      }
      sb.append("weavergirl_plugin_interceptors{plugin=\"")
          .append(escape(plugin.getName()))
          .append("\"} ")
          .append(plugin.getInterceptorCount())
          .append("\n");
    }
    sb.append("\n");
  }

  /**
   * Health checks contributed through {@code PluginContext.registerHealthCheck}.
   *
   * <p>Evaluated on this scrape thread, exactly like {@code MetricSource}; checks are expected to be
   * cheap. Only the active result and its timestamp are exported — no history. An empty registry
   * produces no series, so a deployment without checks looks the same as before.
   */
  private void appendHealthCheckMetrics(StringBuilder sb) {
    HealthReport report;
    try {
      report = HealthChecks.checkAll();
    } catch (RuntimeException e) {
      return;
    }
    if (report == null || report.getComponentCount() == 0) {
      return;
    }

    sb.append("# HELP weavergirl_health_overall Overall result of plugin health checks\n");
    sb.append("# TYPE weavergirl_health_overall gauge\n");
    sb.append("weavergirl_health_overall{status=\"")
        .append(statusLabel(report.getOverallStatus()))
        .append("\"} 1\n");

    sb.append("# HELP weavergirl_health_check Result of one plugin health check\n");
    sb.append("# TYPE weavergirl_health_check gauge\n");
    for (Map.Entry<String, HealthCheckResult> entry : report.getComponents().entrySet()) {
      sb.append("weavergirl_health_check{component=\"")
          .append(escape(entry.getKey()))
          .append("\",status=\"")
          .append(statusLabel(entry.getValue().getStatus()))
          .append("\"} 1\n");
    }

    sb.append("# HELP weavergirl_health_check_timestamp_seconds When this check last ran\n");
    sb.append("# TYPE weavergirl_health_check_timestamp_seconds gauge\n");
    for (String component : report.getComponents().keySet()) {
      sb.append("weavergirl_health_check_timestamp_seconds{component=\"")
          .append(escape(component))
          .append("\"} ")
          .append(formatNumber(report.getTimestamp() / 1000.0))
          .append("\n");
    }
    sb.append("\n");
  }

  private static String statusLabel(HealthCheckResult.Status status) {
    return status == null ? "unknown" : status.name().toLowerCase(java.util.Locale.ROOT);
  }

  /**
   * How much each plugin-contributed {@link
   * com.github.cc11001100.weavergirl.api.tracing.SpanProcessor} saw, kept and dropped.
   *
   * <p>An aggressive filter silently removes data; these counters make the difference between "the
   * application is quiet" and "a processor is eating every span" visible.
   */
  private void appendSpanProcessorMetrics(StringBuilder sb) {
    Map<String, SpanProcessorStats> stats;
    try {
      stats = SpanProcessors.getStats();
    } catch (RuntimeException e) {
      return;
    }
    if (stats == null || stats.isEmpty()) {
      return;
    }

    sb.append("# HELP weavergirl_span_processor_processed_total Spans a processor kept\n");
    sb.append("# TYPE weavergirl_span_processor_processed_total counter\n");
    for (Map.Entry<String, SpanProcessorStats> entry : stats.entrySet()) {
      sb.append("weavergirl_span_processor_processed_total{processor=\"")
          .append(escape(entry.getKey()))
          .append("\"} ")
          .append(entry.getValue().getProcessed())
          .append("\n");
    }

    sb.append("# HELP weavergirl_span_processor_dropped_total Spans a processor dropped\n");
    sb.append("# TYPE weavergirl_span_processor_dropped_total counter\n");
    for (Map.Entry<String, SpanProcessorStats> entry : stats.entrySet()) {
      sb.append("weavergirl_span_processor_dropped_total{processor=\"")
          .append(escape(entry.getKey()))
          .append("\"} ")
          .append(entry.getValue().getDropped())
          .append("\n");
    }

    sb.append("# HELP weavergirl_span_processor_errors_total Span processor invocations that threw\n");
    sb.append("# TYPE weavergirl_span_processor_errors_total counter\n");
    for (Map.Entry<String, SpanProcessorStats> entry : stats.entrySet()) {
      sb.append("weavergirl_span_processor_errors_total{processor=\"")
          .append(escape(entry.getKey()))
          .append("\"} ")
          .append(entry.getValue().getFailures())
          .append("\n");
    }
    sb.append("\n");
  }

  /**
   * Per-sample decisions of plugin-contributed {@link
   * com.github.cc11001100.weavergirl.api.observability.MetricProcessor}s. A processor that drops
   * every sample looks exactly like a source that stopped reporting unless the drop count is
   * observable, which is what these series exist for.
   */
  private void appendMetricProcessorMetrics(StringBuilder sb) {
    Map<String, MetricProcessorStats> stats;
    try {
      stats = MetricProcessors.getStats();
    } catch (RuntimeException e) {
      return;
    }
    if (stats == null || stats.isEmpty()) {
      return;
    }

    sb.append("# HELP weavergirl_metric_processor_processed_total Metric samples a processor kept\n");
    sb.append("# TYPE weavergirl_metric_processor_processed_total counter\n");
    for (Map.Entry<String, MetricProcessorStats> entry : stats.entrySet()) {
      sb.append("weavergirl_metric_processor_processed_total{processor=\"")
          .append(escape(entry.getKey()))
          .append("\"} ")
          .append(entry.getValue().getProcessed())
          .append("\n");
    }

    sb.append("# HELP weavergirl_metric_processor_dropped_total Metric samples a processor dropped\n");
    sb.append("# TYPE weavergirl_metric_processor_dropped_total counter\n");
    for (Map.Entry<String, MetricProcessorStats> entry : stats.entrySet()) {
      sb.append("weavergirl_metric_processor_dropped_total{processor=\"")
          .append(escape(entry.getKey()))
          .append("\"} ")
          .append(entry.getValue().getDropped())
          .append("\n");
    }

    sb.append("# HELP weavergirl_metric_processor_errors_total Metric processor invocations that threw\n");
    sb.append("# TYPE weavergirl_metric_processor_errors_total counter\n");
    for (Map.Entry<String, MetricProcessorStats> entry : stats.entrySet()) {
      sb.append("weavergirl_metric_processor_errors_total{processor=\"")
          .append(escape(entry.getKey()))
          .append("\"} ")
          .append(entry.getValue().getFailures())
          .append("\n");
    }
    sb.append("\n");
  }

  /**
   * Per-event decisions of plugin-contributed {@link
   * com.github.cc11001100.weavergirl.api.event.InterceptorEventTransformer}s. A transformer that
   * drops every event looks exactly like a plugin that stopped publishing unless the drop count is
   * observable.
   */
  private void appendEventTransformerMetrics(StringBuilder sb) {
    Map<String, EventTransformerStats> stats;
    try {
      stats = EventTransformers.getStats();
    } catch (RuntimeException e) {
      return;
    }
    if (stats == null || stats.isEmpty()) {
      return;
    }

    sb.append("# HELP weavergirl_event_transformer_processed_total Events a transformer kept\n");
    sb.append("# TYPE weavergirl_event_transformer_processed_total counter\n");
    for (Map.Entry<String, EventTransformerStats> entry : stats.entrySet()) {
      sb.append("weavergirl_event_transformer_processed_total{transformer=\"")
          .append(escape(entry.getKey()))
          .append("\"} ")
          .append(entry.getValue().getProcessed())
          .append("\n");
    }

    sb.append("# HELP weavergirl_event_transformer_dropped_total Events a transformer dropped\n");
    sb.append("# TYPE weavergirl_event_transformer_dropped_total counter\n");
    for (Map.Entry<String, EventTransformerStats> entry : stats.entrySet()) {
      sb.append("weavergirl_event_transformer_dropped_total{transformer=\"")
          .append(escape(entry.getKey()))
          .append("\"} ")
          .append(entry.getValue().getDropped())
          .append("\n");
    }

    sb.append("# HELP weavergirl_event_transformer_errors_total Event transformer invocations that threw\n");
    sb.append("# TYPE weavergirl_event_transformer_errors_total counter\n");
    for (Map.Entry<String, EventTransformerStats> entry : stats.entrySet()) {
      sb.append("weavergirl_event_transformer_errors_total{transformer=\"")
          .append(escape(entry.getKey()))
          .append("\"} ")
          .append(entry.getValue().getFailures())
          .append("\n");
    }
    sb.append("\n");
  }

  /**
   * Decisions made by the active plugin-contributed sampling strategy. Nothing is emitted while the
   * built-in adaptive sampling is the only gate, so a scrape never implies a strategy is installed
   * when it isn't. A rising {@code errors} series means a strategy is throwing and being bypassed.
   */
  private void appendSamplingStrategyMetrics(StringBuilder sb) {
    String strategy;
    long kept;
    long rejected;
    long failed;
    try {
      strategy = SamplingStrategyRegistry.getActiveName();
      kept = SamplingStrategyRegistry.getSampled();
      rejected = SamplingStrategyRegistry.getDropped();
      failed = SamplingStrategyRegistry.getFailures();
    } catch (RuntimeException e) {
      return;
    }
    if (kept == 0 && rejected == 0 && failed == 0) {
      return;
    }

    sb.append("# HELP weavergirl_sampling_decisions_total Sampling decisions by the active strategy\n");
    sb.append("# TYPE weavergirl_sampling_decisions_total counter\n");
    sb.append("weavergirl_sampling_decisions_total{strategy=\"")
        .append(escape(strategy))
        .append("\",decision=\"kept\"} ")
        .append(kept)
        .append("\n");
    sb.append("weavergirl_sampling_decisions_total{strategy=\"")
        .append(escape(strategy))
        .append("\",decision=\"dropped\"} ")
        .append(rejected)
        .append("\n");
    sb.append("# HELP weavergirl_sampling_strategy_errors_total Sampling strategy invocations that threw\n");
    sb.append("# TYPE weavergirl_sampling_strategy_errors_total counter\n");
    sb.append("weavergirl_sampling_strategy_errors_total{strategy=\"")
        .append(escape(strategy))
        .append("\"} ")
        .append(failed)
        .append("\n\n");
  }

  /**
   * Delivery counters for plugin-contributed {@link
   * com.github.cc11001100.weavergirl.api.observability.SpanSink}s. A sink's failures are invisible
   * from the application side (they are isolated and rate-limit logged), so this is how a failing
   * user backend shows up.
   */
  private void appendSpanSinkMetrics(StringBuilder sb) {
    Map<String, SpanSinkStats> stats;
    try {
      stats = SpanSinks.getSinkStats();
    } catch (RuntimeException e) {
      return;
    }
    if (stats == null || stats.isEmpty()) {
      return;
    }

    sb.append("# HELP weavergirl_span_sink_deliveries_total Spans handed to a SpanSink\n");
    sb.append("# TYPE weavergirl_span_sink_deliveries_total counter\n");
    for (Map.Entry<String, SpanSinkStats> entry : stats.entrySet()) {
      sb.append("weavergirl_span_sink_deliveries_total{sink=\"")
          .append(escape(entry.getKey()))
          .append("\"} ")
          .append(entry.getValue().getDeliveries())
          .append("\n");
    }

    sb.append("# HELP weavergirl_span_sink_errors_total SpanSink callbacks that threw\n");
    sb.append("# TYPE weavergirl_span_sink_errors_total counter\n");
    for (Map.Entry<String, SpanSinkStats> entry : stats.entrySet()) {
      sb.append("weavergirl_span_sink_errors_total{sink=\"")
          .append(escape(entry.getKey()))
          .append("\"} ")
          .append(entry.getValue().getFailures())
          .append("\n");
    }
    sb.append("\n");
  }

  /** JVM gauges: memory, threads, classes, GC and uptime. */
  private void appendJvmMetrics(StringBuilder sb) {
    try {
      MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
      sb.append("# HELP weavergirl_jvm_memory_used_bytes Bytes of JVM memory currently in use\n");
      sb.append("# TYPE weavergirl_jvm_memory_used_bytes gauge\n");
      sb.append(
          "# HELP weavergirl_jvm_memory_committed_bytes Bytes of JVM memory committed for use\n");
      sb.append("# TYPE weavergirl_jvm_memory_committed_bytes gauge\n");
      sb.append("# HELP weavergirl_jvm_memory_max_bytes Maximum bytes the JVM may use\n");
      sb.append("# TYPE weavergirl_jvm_memory_max_bytes gauge\n");
      appendMemoryUsage(sb, "heap", memory.getHeapMemoryUsage());
      appendMemoryUsage(sb, "nonheap", memory.getNonHeapMemoryUsage());

      ThreadMXBean threads = ManagementFactory.getThreadMXBean();
      sb.append("# HELP weavergirl_jvm_threads_current Live JVM threads\n");
      sb.append("# TYPE weavergirl_jvm_threads_current gauge\n");
      sb.append("weavergirl_jvm_threads_current ").append(threads.getThreadCount()).append("\n");
      sb.append("# HELP weavergirl_jvm_threads_peak Peak live JVM threads\n");
      sb.append("# TYPE weavergirl_jvm_threads_peak gauge\n");
      sb.append("weavergirl_jvm_threads_peak ").append(threads.getPeakThreadCount()).append("\n\n");

      ClassLoadingMXBean classes = ManagementFactory.getClassLoadingMXBean();
      sb.append("# HELP weavergirl_jvm_classes_loaded Classes currently loaded\n");
      sb.append("# TYPE weavergirl_jvm_classes_loaded gauge\n");
      sb.append("weavergirl_jvm_classes_loaded ")
          .append(classes.getLoadedClassCount())
          .append("\n\n");

      RuntimeMXBean runtime = ManagementFactory.getRuntimeMXBean();
      sb.append("# HELP weavergirl_jvm_uptime_seconds JVM uptime in seconds\n");
      sb.append("# TYPE weavergirl_jvm_uptime_seconds gauge\n");
      sb.append("weavergirl_jvm_uptime_seconds ")
          .append(formatNumber(runtime.getUptime() / 1000.0))
          .append("\n\n");

      sb.append("# HELP weavergirl_jvm_gc_collection_count_total Completed garbage collections\n");
      sb.append("# TYPE weavergirl_jvm_gc_collection_count_total counter\n");
      for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
        if (gc.getCollectionCount() < 0) {
          continue;
        }
        sb.append("weavergirl_jvm_gc_collection_count_total{gc=\"")
            .append(escape(gc.getName()))
            .append("\"} ")
            .append(gc.getCollectionCount())
            .append("\n");
      }
      sb.append(
          "# HELP weavergirl_jvm_gc_collection_time_seconds_total Time spent collecting garbage\n");
      sb.append("# TYPE weavergirl_jvm_gc_collection_time_seconds_total counter\n");
      for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
        if (gc.getCollectionTime() < 0) {
          continue;
        }
        sb.append("weavergirl_jvm_gc_collection_time_seconds_total{gc=\"")
            .append(escape(gc.getName()))
            .append("\"} ")
            .append(formatNumber(gc.getCollectionTime() / 1000.0))
            .append("\n");
      }
      sb.append("\n");
    } catch (RuntimeException e) {
      // ManagementFactory is best-effort: keep whatever was rendered before the failure.
    }
  }

  private void appendMemoryUsage(StringBuilder sb, String area, MemoryUsage usage) {
    if (usage == null) {
      return;
    }
    sb.append("weavergirl_jvm_memory_used_bytes{area=\"")
        .append(area)
        .append("\"} ")
        .append(usage.getUsed())
        .append("\n");
    sb.append("weavergirl_jvm_memory_committed_bytes{area=\"")
        .append(area)
        .append("\"} ")
        .append(usage.getCommitted())
        .append("\n");
    // -1 means the JVM does not define a maximum for this pool.
    if (usage.getMax() >= 0) {
      sb.append("weavergirl_jvm_memory_max_bytes{area=\"")
          .append(area)
          .append("\"} ")
          .append(usage.getMax())
          .append("\n");
    }
  }

  /**
   * Business metrics recorded through {@link MetricRegistry}, one series per snapshot.
   *
   * <p>The registry accepts arbitrary names such as {@code request.duration_ms}, which are not
   * valid Prometheus metric names, so the exported metric is always {@code weavergirl_metric_*} and
   * the original name travels as the {@code metric} label alongside the snapshot's labels.
   */
  private void appendRegistryMetrics(StringBuilder sb) {
    Map<String, MetricSnapshot> snapshots;
    try {
      snapshots = MetricRegistry.snapshotAll();
    } catch (RuntimeException e) {
      return;
    }
    boolean hasData = false;
    for (MetricSnapshot snapshot : snapshots.values()) {
      if (snapshot != null && snapshot.getCount() > 0) {
        hasData = true;
        break;
      }
    }
    if (!hasData) {
      // Idle windows (all samples evicted) produce no series rather than stale zeros.
      return;
    }

    String[] suffixes = {"count", "sum", "avg", "min", "max", "p50", "p90", "p95", "p99"};
    for (String suffix : suffixes) {
      sb.append("# HELP weavergirl_metric_")
          .append(suffix)
          .append(" Windowed value of a MetricRegistry business metric\n");
      sb.append("# TYPE weavergirl_metric_").append(suffix).append(" gauge\n");
      for (Map.Entry<String, MetricSnapshot> entry : snapshots.entrySet()) {
        MetricSnapshot snapshot = entry.getValue();
        if (snapshot == null || snapshot.getCount() <= 0) {
          continue;
        }
        sb.append("weavergirl_metric_")
            .append(suffix)
            .append("{")
            .append(registryLabels(entry.getKey(), snapshot))
            .append("} ")
            .append(formatNumber(valueFor(snapshot, suffix)))
            .append("\n");
      }
    }
    sb.append("\n");
  }

  private static double valueFor(MetricSnapshot snapshot, String suffix) {
    switch (suffix) {
      case "count":
        return snapshot.getCount();
      case "sum":
        return snapshot.getSum();
      case "avg":
        return snapshot.getAvg();
      case "min":
        return snapshot.getMin();
      case "max":
        return snapshot.getMax();
      case "p50":
        return snapshot.getPercentile(0.5);
      case "p90":
        return snapshot.getPercentile(0.9);
      case "p95":
        return snapshot.getPercentile(0.95);
      case "p99":
        return snapshot.getPercentile(0.99);
      default:
        return 0;
    }
  }

  /**
   * Build the label set for one registry snapshot: {@code metric="<base name>"} plus every label
   * the caller recorded, with label names sanitized to the Prometheus grammar.
   */
  private String registryLabels(String key, MetricSnapshot snapshot) {
    StringBuilder labels = new StringBuilder();
    labels.append("metric=\"").append(escape(baseMetricName(key))).append("\"");
    for (Map.Entry<String, String> label : snapshot.getLabels().entrySet()) {
      labels
          .append(",")
          .append(sanitizeLabelName(label.getKey()))
          .append("=\"")
          .append(escape(label.getValue()))
          .append("\"");
    }
    return labels.toString();
  }

  private static String baseMetricName(String key) {
    int brace = key.indexOf('{');
    return brace < 0 ? key : key.substring(0, brace);
  }

  private static String sanitizeLabelName(String name) {
    if (name == null || name.isEmpty()) {
      return "label";
    }
    StringBuilder out = new StringBuilder(name.length());
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      boolean valid =
          (c >= 'a' && c <= 'z')
              || (c >= 'A' && c <= 'Z')
              || c == '_'
              || (i > 0 && c >= '0' && c <= '9');
      out.append(valid ? c : '_');
    }
    return out.toString();
  }

  /** Prometheus numbers: integers stay integral, fractions use plain decimal notation. */
  static String formatNumber(double value) {
    if (Double.isNaN(value)) {
      return "NaN";
    }
    if (Double.isInfinite(value)) {
      return value > 0 ? "+Inf" : "-Inf";
    }
    if (value == Math.rint(value) && Math.abs(value) < 1e15) {
      return Long.toString((long) value);
    }
    return Double.toString(value);
  }

  private static String escape(String s) {
    if (s == null) return "";
    return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
  }
}
