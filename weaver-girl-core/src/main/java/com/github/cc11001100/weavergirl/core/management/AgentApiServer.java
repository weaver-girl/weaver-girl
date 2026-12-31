package com.github.cc11001100.weavergirl.core.management;

import com.github.cc11001100.weavergirl.api.alert.AlertEngine;
import com.github.cc11001100.weavergirl.api.context.ContextPropagatorRegistry;
import com.github.cc11001100.weavergirl.api.http.EndpointBinding;
import com.github.cc11001100.weavergirl.api.context.ContextSnapshot;
import com.github.cc11001100.weavergirl.api.metrics.MetricRegistry;
import com.github.cc11001100.weavergirl.api.plugin.PluginManager;
import com.github.cc11001100.weavergirl.api.security.SecurityAuditLog;
import com.github.cc11001100.weavergirl.api.security.SecurityPolicy;
import com.github.cc11001100.weavergirl.api.tracing.SpanContext;
import com.github.cc11001100.weavergirl.api.tracing.Tracer;
import com.github.cc11001100.weavergirl.core.status.AgentStatus;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.ThreadMXBean;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lightweight REST API for querying agent status and management.
 *
 * <p>Endpoints:
 *
 * <ul>
 *   <li>{@code GET /status} — agent status, plugins, interceptors
 *   <li>{@code GET /plugins} — plugin list with state
 *   <li>{@code GET /config} — current dynamic config
 *   <li>{@code GET /topology} — service topology graph
 *   <li>{@code GET /alerts} — alert history
 *   <li>{@code GET /metrics} — metric snapshots
 *   <li>{@code GET /diagnostics} — full diagnostics report
 *   <li>{@code GET /diagnostics/faults} — recent hook faults as JSON
 *   <li>{@code GET /jvm} — heap, non-heap, garbage collectors, and live threads
 *   <li>{@code GET /errors} — transformation and interceptor error counters
 *   <li>{@code GET /traces} — current/live span and thread context snapshot
 *   <li>{@code GET /context/propagators} — registered cross-thread propagators
 *   <li>{@code GET /events} — recent interceptor event history
 *   <li>{@code GET /audit} — security audit log records
 *   <li>{@code GET /lifecycle} — recent lifecycle event history
 *   <li>{@code GET /security/policy} — current security policy summary
 *   <li>{@code GET|POST /pointcuts/preview} — what a pointcut expression would weave, answered
 *       from class files without loading them (see {@link PointcutPreviewService})
 * </ul>
 *
 * @since 1.2.0
 */
public class AgentApiServer {

  private static final Logger log = LoggerFactory.getLogger(AgentApiServer.class);

  private HttpServer server;
  private final int port;
  /** Bind address, null means loopback. */
  private final String bindAddress;
  /** Executor ceiling, 0 means the default. */
  private final int maxThreads;
  /** Bearer token the endpoints require, null means none. */
  private final String authToken;

  public AgentApiServer(int port) {
    this(port, null, 0, null);
  }

  /**
   * @param bindAddress address to bind, or null for the loopback default
   * @param maxThreads executor ceiling, or 0 for the default
   * @param authToken bearer token the endpoints require, or null for none
   */
  public AgentApiServer(int port, String bindAddress, int maxThreads, String authToken) {
    this.port = port;
    this.bindAddress = bindAddress;
    this.maxThreads = maxThreads;
    this.authToken = authToken;
  }

  /** Start the API server. */
  public void start() throws IOException {
    server = EndpointBinding.create(bindAddress, port, maxThreads);

    server.createContext("/status", guarded(this::handleStatus));
    server.createContext("/plugins", guarded(this::handlePlugins));
    server.createContext("/topology", guarded(this::handleTopology));
    server.createContext("/alerts", guarded(this::handleAlerts));
    server.createContext("/metrics", guarded(this::handleMetrics));
    server.createContext("/diagnostics", guarded(this::handleDiagnostics));
    server.createContext("/diagnostics/faults", guarded(this::handleFaults));
    server.createContext("/jvm", guarded(this::handleJvm));
    server.createContext("/errors", guarded(this::handleErrors));
    server.createContext("/traces", guarded(this::handleTraces));
    server.createContext("/context/propagators", guarded(this::handleContextPropagators));
    server.createContext("/events", guarded(this::handleEvents));
    server.createContext("/audit", guarded(this::handleAudit));
    server.createContext("/lifecycle", guarded(this::handleLifecycle));
    server.createContext("/security/policy", guarded(this::handleSecurityPolicy));
    // AI-native control: a natural-language instruction handed to the configured model, turned into
    // a Hook action and applied. 503 when the ai-control capability is not enabled, so a caller
    // learns why instead of getting a silent no-op.
    server.createContext("/ai/command", guarded(this::handleAiCommand));
    // The recent AI judgements, for an operator: who asked, the verdict and the engine's rationale.
    // The subject's payload is never included; only its id and category.
    server.createContext("/ai/decisions", guarded(this::handleAiDecisions));
    // The process-wide AI switch: GET reports it, POST {"enabled":true|false} flips it. A refused
    // call is the operator's lever for "stop spending now" without unloading the capability.
    server.createContext("/ai/state", guarded(this::handleAiState));
    // The pointcut preview: the answer to "why is this hook not firing?" without loading a class.
    server.createContext("/pointcuts/preview", guarded(this::handlePointcutPreview));

    // The executor is set by EndpointBinding.create: bounded, daemon threads.
    server.start();
    log.info("[AgentApiServer] REST API started on port {}", port);
  }

  /**
   * Wrap one handler with the token check.
   *
   * <p>{@code HttpServer} matches contexts by longest prefix, so a shared root handler would only
   * see paths no other context claimed. Each endpoint therefore gets the check itself.
   */
  private com.sun.net.httpserver.HttpHandler guarded(
      final com.sun.net.httpserver.HttpHandler handler) {
    if (authToken == null || authToken.trim().isEmpty()) {
      return handler;
    }
    return exchange -> {
      if (!EndpointBinding.authorized(
          exchange.getRequestHeaders().getFirst("Authorization"), authToken)) {
        EndpointBinding.challenge(exchange);
        return;
      }
      handler.handle(exchange);
    };
  }

  /** Stop the API server. */
  public void stop() {
    if (server != null) {
      server.stop(1);
      log.info("[AgentApiServer] REST API stopped");
    }
  }

  public int getPort() {
    return port;
  }

  // ===== Handlers =====

  private void handleStatus(HttpExchange exchange) throws IOException {
    AgentMonitor monitor = AgentMonitor.getInstance();
    AgentDiagnostics diagnostics = AgentDiagnostics.getInstance();

    StringBuilder json = new StringBuilder();
    json.append("{");
    json.append("\"status\":\"UP\",");
    json.append("\"interceptorCount\":")
        .append(monitor.getInterceptorDefinitionCount())
        .append(",");
    json.append("\"pluginCount\":").append(monitor.getPluginCount()).append(",");
    json.append("\"transformedClasses\":").append(monitor.getTransformedClassCount()).append(",");
    json.append("\"totalIntercepts\":").append(monitor.getTotalInterceptCount()).append(",");
    json.append("\"faultCount\":").append(diagnostics.getFaults().size());
    // The AI bases, when the capability is loaded. Absent (not false) when nothing is installed,
    // so an operator can tell "AI is off" from "AI is on and quiet".
    java.util.Map<String, Object> ai =
        com.github.cc11001100.weavergirl.api.ai.AiServices.snapshot();
    // A model call ledger can exist even when the bases are installed but currently switched off,
    // so the section is also emitted for a switched-off AI or any recorded call.
    if (Boolean.TRUE.equals(ai.get("available"))
        || Boolean.TRUE.equals(ai.get("pipeline"))
        || (ai.get("contributedEngines") instanceof Number
            && ((Number) ai.get("contributedEngines")).intValue() > 0)
        || Boolean.FALSE.equals(ai.get("enabled"))
        || hasRecordedModelCalls(ai)) {
      json.append(",\"ai\":");
      appendAiSnapshot(json, ai);
    }
    json.append("}");
    sendJson(exchange, json.toString());
  }

  /** Renders the AI facade snapshot as a JSON object; the model name only, never a credential. */
  private static void appendAiSnapshot(StringBuilder json, java.util.Map<String, Object> ai) {
    json.append("{");
    json.append("\"available\":").append(Boolean.TRUE.equals(ai.get("available"))).append(",");
    json.append("\"model\":\"").append(esc(String.valueOf(ai.get("model")))).append("\",");
    json.append("\"pipeline\":").append(Boolean.TRUE.equals(ai.get("pipeline"))).append(",");
    Object contributed = ai.get("contributedEngines");
    json.append("\"contributedEngines\":")
        .append(contributed instanceof Number ? ((Number) contributed).intValue() : 0);
    Object recent = ai.get("recentDecisions");
    json.append(",\"recentDecisions\":")
        .append(recent instanceof Number ? ((Number) recent).intValue() : 0);
    json.append(",\"enabled\":").append(!Boolean.FALSE.equals(ai.get("enabled")));
    Object queued = ai.get("queued");
    json.append(",\"queued\":").append(queued instanceof Number ? ((Number) queued).intValue() : 0);
    Object dropped = ai.get("dropped");
    json.append(",\"dropped\":")
        .append(dropped instanceof Number ? ((Number) dropped).longValue() : 0L);
    json.append(",\"propagateContext\":")
        .append(!Boolean.FALSE.equals(ai.get("propagateContext")));
    json.append(",\"modelCalls\":");
    Object calls = ai.get("modelCalls");
    json.append(calls instanceof java.util.Map ? modelCallsJson((java.util.Map<?, ?>) calls) : "{}");
    json.append("}");
  }

  /** True when at least one requester has a recorded model call. */
  private static boolean hasRecordedModelCalls(java.util.Map<String, Object> ai) {
    Object calls = ai.get("modelCalls");
    return calls instanceof java.util.Map && !((java.util.Map<?, ?>) calls).isEmpty();
  }

  /** Renders the per-requester model-call totals; values are counts only, never a prompt or key. */
  private static String modelCallsJson(java.util.Map<?, ?> calls) {
    StringBuilder out = new StringBuilder("{");
    boolean first = true;
    for (java.util.Map.Entry<?, ?> entry : calls.entrySet()) {
      if (!first) {
        out.append(',');
      }
      first = false;
      out.append("\"").append(esc(String.valueOf(entry.getKey()))).append("\":");
      if (!(entry.getValue() instanceof java.util.Map)) {
        out.append("{}");
        continue;
      }
      java.util.Map<?, ?> row = (java.util.Map<?, ?>) entry.getValue();
      out.append("{\"model\":\"").append(esc(String.valueOf(row.get("model"))));
      out.append("\",\"calls\":").append(numeric(row.get("calls")));
      out.append(",\"failures\":").append(numeric(row.get("failures")));
      out.append(",\"durationMs\":").append(numeric(row.get("durationMs")));
      out.append("}");
    }
    return out.append("}").toString();
  }

  /** A recorded counter as a JSON number, 0 for a missing or non-numeric value. */
  private static long numeric(Object value) {
    return value instanceof Number ? ((Number) value).longValue() : 0L;
  }

  /**
   * Handles {@code GET /ai/decisions}: the recent judgements, oldest first.
   *
   * <p>Every record names the requester, the pipeline, the subject's id and category (never its
   * payload), the verdict, the confidence and the engine's rationale — what an audit trail needs to
   * answer "why was this suppressed" without holding application values.
   */
  private void handleAiDecisions(HttpExchange exchange) throws IOException {
    if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
      sendError(exchange, 405, "GET required");
      return;
    }
    java.util.List<com.github.cc11001100.weavergirl.api.ai.AiServices.DecisionRecord> records =
        com.github.cc11001100.weavergirl.api.ai.AiServices.recentDecisions();
    StringBuilder json = new StringBuilder("{\"decisions\":[");
    for (int i = 0; i < records.size(); i++) {
      if (i > 0) {
        json.append(',');
      }
      com.github.cc11001100.weavergirl.api.ai.AiServices.DecisionRecord record = records.get(i);
      json.append("{");
      json.append("\"timestamp\":").append(record.timestamp()).append(',');
      json.append("\"requester\":\"").append(esc(record.requester())).append("\",");
      json.append("\"pipeline\":\"").append(esc(record.pipeline())).append("\",");
      json.append("\"subjectId\":\"").append(esc(record.subjectId())).append("\",");
      json.append("\"category\":\"").append(esc(record.category())).append("\",");
      json.append("\"verdict\":\"").append(esc(record.verdict())).append("\",");
      json.append("\"confidence\":").append(record.confidence()).append(',');
      json.append("\"actionable\":").append(record.actionable()).append(',');
      json.append("\"engine\":\"").append(esc(record.engine())).append("\",");
      json.append("\"rationale\":\"").append(esc(record.rationale())).append("\",");
      json.append("\"undecided\":").append(record.isUndecided());
      json.append("}");
    }
    json.append("],\"count\":").append(records.size()).append("}");
    sendJson(exchange, json.toString());
  }

  private void handlePlugins(HttpExchange exchange) throws IOException {
    PluginManager pm = PluginManager.getInstance();
    StringBuilder json = new StringBuilder("{\"plugins\":[");
    if (pm != null) {
      List<com.github.cc11001100.weavergirl.api.plugin.PluginInfo> plugins = pm.getAllPluginInfo();
      for (int i = 0; i < plugins.size(); i++) {
        if (i > 0) json.append(",");
        com.github.cc11001100.weavergirl.api.plugin.PluginInfo p = plugins.get(i);
        json.append("{");
        json.append("\"name\":\"").append(esc(p.getName())).append("\",");
        json.append("\"state\":\"").append(p.getState()).append("\",");
        json.append("\"interceptors\":").append(p.getInterceptorCount());
        json.append("}");
      }
    }
    json.append("],\"activeCount\":").append(pm != null ? pm.getActivePluginCount() : 0);
    json.append("}");
    sendJson(exchange, json.toString());
  }

  private void handleTopology(HttpExchange exchange) throws IOException {
    String json = com.github.cc11001100.weavergirl.core.topology.TopologyJsonExporter.export();
    sendJson(exchange, json);
  }

  private void handleAlerts(HttpExchange exchange) throws IOException {
    // The alert history is the process-wide one (api.alert.AlertEngine), not an injected engine:
    // AgentApiServer is parent-first, and referencing a core.alert.AlertEngine instance here
    // would make it load that (isolated) type from the system loader -- a second copy.
    List<com.github.cc11001100.weavergirl.api.alert.AlertEvent> alerts = AlertEngine.getHistory();
    StringBuilder json = new StringBuilder("{\"alerts\":[");
    for (int i = 0; i < alerts.size(); i++) {
      if (i > 0) json.append(",");
      com.github.cc11001100.weavergirl.api.alert.AlertEvent a = alerts.get(i);
      json.append("{");
      json.append("\"rule\":\"").append(esc(a.getRuleName())).append("\",");
      json.append("\"severity\":\"").append(esc(a.getSeverity())).append("\",");
      json.append("\"message\":\"").append(esc(a.getMessage())).append("\",");
      json.append("\"value\":").append(a.getActualValue()).append(",");
      json.append("\"threshold\":").append(a.getThreshold());
      json.append("}");
    }
    json.append("],\"count\":").append(alerts.size());
    json.append("}");
    sendJson(exchange, json.toString());
  }

  private void handleMetrics(HttpExchange exchange) throws IOException {
    java.util.Map<String, com.github.cc11001100.weavergirl.api.metrics.MetricSnapshot> snapshots =
        MetricRegistry.snapshotAll();
    StringBuilder json = new StringBuilder("{\"metrics\":{");
    boolean first = true;
    for (java.util.Map.Entry<String, com.github.cc11001100.weavergirl.api.metrics.MetricSnapshot>
        e : snapshots.entrySet()) {
      if (!first) json.append(",");
      first = false;
      com.github.cc11001100.weavergirl.api.metrics.MetricSnapshot s = e.getValue();
      json.append("\"").append(esc(e.getKey())).append("\":{");
      json.append("\"count\":").append(s.getCount()).append(",");
      json.append("\"sum\":").append(String.format("%.2f", s.getSum())).append(",");
      json.append("\"avg\":").append(String.format("%.2f", s.getAvg())).append(",");
      json.append("\"min\":").append(String.format("%.2f", s.getMin())).append(",");
      json.append("\"max\":").append(String.format("%.2f", s.getMax())).append(",");
      json.append("\"p50\":").append(String.format("%.2f", s.getPercentile(0.50))).append(",");
      json.append("\"p95\":").append(String.format("%.2f", s.getPercentile(0.95))).append(",");
      json.append("\"p99\":").append(String.format("%.2f", s.getPercentile(0.99))).append(",");
      json.append("\"ratePerSecond\":").append(String.format("%.2f", s.getRatePerSecond()));
      if (!s.getLabels().isEmpty()) {
        json.append(",\"labels\":{");
        boolean lf = true;
        for (java.util.Map.Entry<String, String> le : s.getLabels().entrySet()) {
          if (!lf) json.append(",");
          lf = false;
          json.append("\"")
              .append(esc(le.getKey()))
              .append("\":\"")
              .append(esc(le.getValue()))
              .append("\"");
        }
        json.append("}");
      }
      json.append("}");
    }
    json.append("}}");
    sendJson(exchange, json.toString());
  }

  /**
   * JVM snapshot at request time: heap used, non-heap used, each collector's count and time, and
   * the live thread count. Adapted from the bean set SkyWalking's JVM service reports, without
   * copying that class.
   */
  private void handleJvm(HttpExchange exchange) throws IOException {
    MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
    ThreadMXBean threads = ManagementFactory.getThreadMXBean();
    List<GarbageCollectorMXBean> collectors = ManagementFactory.getGarbageCollectorMXBeans();
    StringBuilder json = new StringBuilder();
    json.append("{\"heapUsed\":").append(memory.getHeapMemoryUsage().getUsed());
    json.append(",\"nonHeapUsed\":").append(memory.getNonHeapMemoryUsage().getUsed());
    json.append(",\"threadCount\":").append(threads.getThreadCount());
    json.append(",\"garbageCollectors\":[");
    for (int i = 0; i < collectors.size(); i++) {
      if (i > 0) {
        json.append(",");
      }
      GarbageCollectorMXBean collector = collectors.get(i);
      json.append("{\"name\":\"").append(esc(collector.getName())).append("\"");
      json.append(",\"collectionCount\":").append(collector.getCollectionCount());
      json.append(",\"collectionTimeMs\":").append(collector.getCollectionTime());
      json.append("}");
    }
    json.append("]}");
    sendJson(exchange, json.toString());
  }

  private void handleFaults(HttpExchange exchange) throws IOException {
    List<AgentDiagnostics.FaultRecord> faults = AgentDiagnostics.getInstance().getFaults();
    StringBuilder json = new StringBuilder("{\"faults\":[");
    for (int i = 0; i < faults.size(); i++) {
      if (i > 0) {
        json.append(",");
      }
      AgentDiagnostics.FaultRecord fault = faults.get(i);
      json.append("{\"type\":\"").append(esc(fault.type)).append("\",");
      json.append("\"message\":\"").append(esc(fault.message)).append("\"}");
    }
    json.append("],\"count\":").append(faults.size()).append("}");
    sendJson(exchange, json.toString());
  }

  /**
   * {@code GET|POST /pointcuts/preview}: what would this expression weave among these classes?
   *
   * <p>GET takes {@code ?expression=...&classes=a,b} (URL-encoded); POST takes a JSON body of
   * {@code {"expression":"...","classes":["a","b"]}} or {@code {"classes":"a,b"}}. Both answers are
   * the same body: {@code matchedClasses}, {@code matchedMethods}, {@code wouldWeave}, plus the
   * notes that say why a candidate produced no answer — a class the agent never rewrites, a class
   * file that could not be read, or a selection part no class file can decide.
   *
   * <p>A rejected expression is a 400 with the parser's own message. Answering 200 with an empty
   * match list would be the silent failure this endpoint exists to remove.
   */
  private void handlePointcutPreview(HttpExchange exchange) throws IOException {
    String method = exchange.getRequestMethod();
    String expression;
    List<String> classes;
    if ("POST".equalsIgnoreCase(method)) {
      String body = readRequestBody(exchange);
      expression = requestField(body, "expression");
      classes = requestStringArray(body, "classes");
      if (classes.isEmpty()) {
        classes = commaSeparated(requestField(body, "classes"));
      }
    } else if ("GET".equalsIgnoreCase(method)) {
      java.util.Map<String, String> query = queryParameters(exchange.getRequestURI().getRawQuery());
      expression = query.get("expression");
      classes = commaSeparated(query.get("classes"));
      if (classes.isEmpty()) {
        classes = commaSeparated(query.get("classNames"));
      }
    } else {
      sendError(exchange, 405, "use GET or POST");
      return;
    }
    if (expression == null || expression.trim().isEmpty()) {
      sendError(exchange, 400, "missing 'expression' parameter");
      return;
    }
    if (classes.isEmpty()) {
      sendError(exchange, 400, "missing 'classes' parameter (comma-separated dotted names)");
      return;
    }
    com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry registry =
        com.github.cc11001100.weavergirl.core.InterceptorHolder.getRegistry();
    if (registry == null) {
      sendError(exchange, 400, "no interceptor registry is installed in this JVM");
      return;
    }
    com.github.cc11001100.weavergirl.api.pointcut.PointcutPreviewResult result =
        PointcutPreviewService.preview(
            expression,
            classes,
            Thread.currentThread().getContextClassLoader(),
            registry);
    if (result.error() != null) {
      sendError(exchange, 400, result.error());
      return;
    }
    sendJson(exchange, pointcutPreviewJson(result));
  }

  /**
   * The preview's JSON body. Package-visible so a test can compare it against the endpoint's
   * output without a second JSON implementation.
   */
  static String pointcutPreviewJson(
      com.github.cc11001100.weavergirl.api.pointcut.PointcutPreviewResult result) {
    StringBuilder json = new StringBuilder();
    json.append("{\"expression\":\"").append(esc(result.expression())).append("\",");
    json.append("\"error\":");
    if (result.error() == null) {
      json.append("null");
    } else {
      json.append("\"").append(esc(result.error())).append("\"");
    }
    json.append(",\"matchedClasses\":[");
    List<String> matchedClasses = result.matchedClasses();
    for (int i = 0; i < matchedClasses.size(); i++) {
      if (i > 0) {
        json.append(",");
      }
      json.append("\"").append(esc(matchedClasses.get(i))).append("\"");
    }
    json.append("],\"matchedMethods\":[");
    List<com.github.cc11001100.weavergirl.api.pointcut.PointcutPreviewResult.MethodMatch> methods =
        result.matchedMethods();
    for (int i = 0; i < methods.size(); i++) {
      if (i > 0) {
        json.append(",");
      }
      com.github.cc11001100.weavergirl.api.pointcut.PointcutPreviewResult.MethodMatch match =
          methods.get(i);
      json.append("{\"className\":\"").append(esc(match.className())).append("\",");
      json.append("\"method\":");
      if (match.method() == null) {
        json.append("null");
      } else {
        json.append("\"").append(esc(match.method())).append("\"");
      }
      json.append(",\"descriptor\":");
      if (match.descriptor() == null) {
        json.append("null");
      } else {
        json.append("\"").append(esc(match.descriptor())).append("\"");
      }
      json.append(",\"mode\":\"").append(esc(match.mode())).append("\",");
      json.append("\"wildcard\":").append(match.isWildcard()).append("}");
    }
    json.append("],\"wouldWeave\":").append(result.wouldWeave()).append(",");
    json.append("\"runtimeOnly\":").append(result.isRuntimeOnly()).append(",");
    json.append("\"notes\":[");
    List<com.github.cc11001100.weavergirl.api.pointcut.PointcutPreviewResult.ClassNote> notes =
        result.notes();
    for (int i = 0; i < notes.size(); i++) {
      if (i > 0) {
        json.append(",");
      }
      com.github.cc11001100.weavergirl.api.pointcut.PointcutPreviewResult.ClassNote note =
          notes.get(i);
      json.append("{\"className\":");
      if (note.className() == null) {
        json.append("null");
      } else {
        json.append("\"").append(esc(note.className())).append("\"");
      }
      json.append(",\"status\":\"").append(note.status().name()).append("\",");
      json.append("\"reason\":\"").append(esc(note.reason())).append("\"}");
    }
    json.append("]}");
    return json.toString();
  }

  /** The request query, URL-decoded; tolerant, an empty map on anything unexpected. */
  private static java.util.Map<String, String> queryParameters(String rawQuery) {
    java.util.Map<String, String> parameters = new java.util.LinkedHashMap<>();
    if (rawQuery == null || rawQuery.isEmpty()) {
      return parameters;
    }
    String[] pairs = rawQuery.split("&");
    for (String pair : pairs) {
      int equals = pair.indexOf('=');
      if (equals < 0) {
        continue;
      }
      try {
        String key = java.net.URLDecoder.decode(pair.substring(0, equals), "UTF-8");
        String value = java.net.URLDecoder.decode(pair.substring(equals + 1), "UTF-8");
        parameters.put(key, value);
      } catch (Exception malformed) {
        // A malformed pair contributes nothing; the handler then reports the missing parameter.
      }
    }
    return parameters;
  }

  /** Splits a comma-separated list, dropping empty entries; null-safe. */
  private static List<String> commaSeparated(String value) {
    List<String> items = new ArrayList<>();
    if (value == null) {
      return items;
    }
    String[] parts = value.split(",");
    for (String part : parts) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        items.add(trimmed);
      }
    }
    return items;
  }

  /**
   * Reads a top-level JSON array of strings under {@code key}, or an empty list.
   *
   * <p>The endpoint accepts both {@code "classes": "a,b"} and {@code "classes": ["a","b"]}; the
   * array form is parsed here with the same tolerant positional scan as {@link #requestField}, so
   * a body cannot make the handler throw.
   */
  private static List<String> requestStringArray(String body, String key) {
    List<String> values = new ArrayList<>();
    if (body == null) {
      return values;
    }
    String quotedKey = "\"" + key + "\"";
    int keyAt = body.indexOf(quotedKey);
    if (keyAt < 0) {
      return values;
    }
    int colon = body.indexOf(':', keyAt + quotedKey.length());
    if (colon < 0) {
      return values;
    }
    int i = colon + 1;
    while (i < body.length() && Character.isWhitespace(body.charAt(i))) {
      i++;
    }
    if (i >= body.length() || body.charAt(i) != '[') {
      return values;
    }
    i++;
    while (i < body.length()) {
      char c = body.charAt(i);
      if (c == ']') {
        return values;
      }
      if (c == '"') {
        values.add(readJsonString(body, i).trim());
        int close = body.indexOf('"', i + 1);
        // A value may contain escaped quotes; scan past them to find the real terminator.
        while (close >= 0 && body.charAt(close - 1) == '\\') {
          close = body.indexOf('"', close + 1);
        }
        i = close < 0 ? body.length() : close + 1;
        continue;
      }
      i++;
    }
    return values;
  }

  private void handleDiagnostics(HttpExchange exchange) throws IOException {
    String report = AgentDiagnostics.getInstance().generateReport();
    sendText(exchange, report);
  }

  private void handleErrors(HttpExchange exchange) throws IOException {
    AgentStatus status = AgentStatus.getInstance();
    StringBuilder json = new StringBuilder();
    json.append("{");
    json.append("\"transformationErrorCount\":")
        .append(status.getTransformationErrorCount())
        .append(",");
    json.append("\"interceptorErrorCount\":")
        .append(status.getInterceptorErrorCount());
    json.append("}");
    sendJson(exchange, json.toString());
  }

  private void handleTraces(HttpExchange exchange) throws IOException {
    sendJson(exchange, tracesJson(Tracer.getCurrentSpan(), ContextSnapshot.capture()));
  }

  /**
   * The {@code /traces} body. Package-visible so a test can build it for a span and a snapshot it
   * supplies: the handler reads both off the request thread, and the server answers on its own
   * thread, whose thread-locals a caller cannot set.
   */
  static String tracesJson(SpanContext span, ContextSnapshot snapshot) {
    StringBuilder json = new StringBuilder();
    json.append("{");
    if (span != null) {
      json.append("\"span\":{");
      json.append("\"traceId\":\"").append(esc(span.getTraceId())).append("\",");
      json.append("\"spanId\":\"").append(esc(span.getSpanId())).append("\",");
      if (span.getParentSpanId() != null) {
        json.append("\"parentSpanId\":\"").append(esc(span.getParentSpanId())).append("\",");
      }
      json.append("\"operationName\":\"").append(esc(span.getOperationName())).append("\",");
      json.append("\"startTimeMs\":").append(span.getStartTimeMs()).append(",");
      json.append("\"sampled\":").append(span.isSampled()).append(",");
      json.append("\"root\":").append(span.isRoot()).append(",");
      if (span.getErrorStatus() != null) {
        json.append("\"errorStatus\":\"").append(esc(span.getErrorStatus())).append("\",");
      }
      json.append("\"baggageCount\":").append(span.getBaggage().size());
      json.append("},");
    }
    json.append("\"threadContext\":{");
    Map<String, Object> threadContext = snapshot.getThreadContext();
    boolean first = true;
    for (Map.Entry<String, Object> entry : threadContext.entrySet()) {
      if (!first) json.append(",");
      first = false;
      json.append("\"").append(esc(entry.getKey())).append("\":\"");
      json.append(esc(entry.getValue() != null ? entry.getValue().toString() : "null"));
      json.append("\"");
    }
    json.append("},");
    json.append("\"hasSpan\":").append(span != null).append(",");
    json.append("\"snapshotEmpty\":").append(snapshot.isEmpty());
    json.append("}");
    return json.toString();
  }

  private void handleContextPropagators(HttpExchange exchange) throws IOException {
    List<com.github.cc11001100.weavergirl.api.context.ContextPropagator> propagators =
        ContextPropagatorRegistry.getAll();
    StringBuilder json = new StringBuilder();
    json.append("{\"propagators\":[");
    for (int i = 0; i < propagators.size(); i++) {
      if (i > 0) json.append(",");
      com.github.cc11001100.weavergirl.api.context.ContextPropagator p = propagators.get(i);
      json.append("{");
      json.append("\"name\":\"").append(esc(p.name())).append("\",");
      json.append("\"priority\":").append(p.priority());
      json.append("}");
    }
    json.append("],\"count\":").append(propagators.size());
    json.append("}");
    sendJson(exchange, json.toString());
  }

  private void handleEvents(HttpExchange exchange) throws IOException {
    List<com.github.cc11001100.weavergirl.api.event.InterceptorEvent> events =
        com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher.getInstance().getHistory();
    StringBuilder json = new StringBuilder("{\"events\":[");
    for (int i = 0; i < events.size(); i++) {
      if (i > 0) json.append(",");
      json.append(
          com.github.cc11001100.weavergirl.core.event.JsonEventListener.render(events.get(i)));
    }
    json.append("],\"count\":").append(events.size());
    json.append("}");
    sendJson(exchange, json.toString());
  }

  private void handleAudit(HttpExchange exchange) throws IOException {
    List<com.github.cc11001100.weavergirl.api.security.AuditRecord> records =
        com.github.cc11001100.weavergirl.api.security.SecurityAuditLog.getRecords();
    StringBuilder json = new StringBuilder("{\"records\":[");
    for (int i = 0; i < records.size(); i++) {
      if (i > 0) json.append(",");
      com.github.cc11001100.weavergirl.api.security.AuditRecord r = records.get(i);
      json.append("{");
      json.append("\"operation\":\"").append(esc(r.getOperation())).append("\",");
      json.append("\"principal\":\"").append(esc(r.getPrincipal())).append("\",");
      json.append("\"target\":\"").append(esc(r.getTarget())).append("\",");
      json.append("\"result\":\"").append(esc(r.getResult())).append("\",");
      json.append("\"detail\":{");
      java.util.Map<String, String> detail = r.getDetails();
      boolean first = true;
      for (java.util.Map.Entry<String, String> entry : detail.entrySet()) {
        if (!first) json.append(",");
        first = false;
        json.append("\"").append(esc(entry.getKey())).append("\":\"");
        json.append(esc(entry.getValue())).append("\"");
      }
      json.append("}");
      json.append("}");
    }
    json.append("],\"count\":").append(records.size());
    json.append("}");
    sendJson(exchange, json.toString());
  }

  private void handleLifecycle(HttpExchange exchange) throws IOException {
    List<com.github.cc11001100.weavergirl.api.event.InterceptorEvent> events =
        com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher.getInstance().getHistory();
    List<com.github.cc11001100.weavergirl.api.event.InterceptorEvent> lifecycleEvents = new ArrayList<>();
    int registryCount = 0;
    int pluginCount = 0;
    for (com.github.cc11001100.weavergirl.api.event.InterceptorEvent e : events) {
      String type = e.getType();
      if ("weaver-girl.lifecycle.registry".equals(type)) {
        registryCount++;
        lifecycleEvents.add(e);
      } else if ("weaver-girl.lifecycle.plugin".equals(type)) {
        pluginCount++;
        lifecycleEvents.add(e);
      }
    }
    StringBuilder json = new StringBuilder("{\"events\":[");
    for (int i = 0; i < lifecycleEvents.size(); i++) {
      if (i > 0) json.append(",");
      com.github.cc11001100.weavergirl.api.event.InterceptorEvent e = lifecycleEvents.get(i);
      json.append("{");
      json.append("\"type\":\"").append(esc(e.getType())).append("\",");
      json.append("\"plugin\":\"").append(esc(e.getPlugin())).append("\",");
      json.append("\"className\":\"").append(esc(e.getClassName())).append("\",");
      json.append("\"methodName\":\"").append(esc(e.getMethodName())).append("\",");
      json.append("\"timestamp\":").append(e.getTimestamp()).append(",");
      json.append("\"durationMs\":").append(e.getDurationMs()).append(",");
      java.util.Map<String, String> attributes = e.getAttributes();
      json.append("\"phase\":\"").append(esc(attributes.get("phase"))).append("\",");
      json.append("\"success\":\"").append(esc(attributes.get("success"))).append("\",");
      json.append("\"detail\":\"").append(esc(attributes.get("detail"))).append("\"");
      json.append("}");
    }
    json.append("],\"count\":").append(lifecycleEvents.size());
    json.append(",\"registryCount\":").append(registryCount);
    json.append(",\"pluginCount\":").append(pluginCount);
    json.append("}");
    sendJson(exchange, json.toString());
  }

  private void handleSecurityPolicy(HttpExchange exchange) throws IOException {
    SecurityPolicy policy = SecurityAuditLog.getPolicy();
    StringBuilder json = new StringBuilder();
    json.append("{");
    json.append("\"defaultAllow\":").append(policy.isClassAllowed("*")).append(",");
    json.append("\"auditAllInterceptions\":").append(policy.shouldAuditAll()).append(",");
    json.append("\"allowPatterns\":[");
    List<String> allow = policy.getAllowPatterns();
    for (int i = 0; i < allow.size(); i++) {
      if (i > 0) json.append(",");
      json.append("\"").append(esc(allow.get(i))).append("\"");
    }
    json.append("],");
    json.append("\"denyPatterns\":[");
    List<String> deny = policy.getDenyPatterns();
    for (int i = 0; i < deny.size(); i++) {
      if (i > 0) json.append(",");
      json.append("\"").append(esc(deny.get(i))).append("\"");
    }
    json.append("]");
    json.append("}");
    sendJson(exchange, json.toString());
  }

  /**
   * Handles {@code POST /ai/command}: {@code {"instruction":"..."}} → the configured model → a
   * Hook action applied through the registry.
   *
   * <p>The AI capability is looked up from {@link
   * com.github.cc11001100.weavergirl.api.plugin.PluginServices} by interface, so this core class
   * never depends on the {@code weaver-girl-runtime-ai} plugin — the same direction every optional
   * capability uses. Without a registered service the endpoint answers {@code 503}; a model or
   * pointcut failure answers {@code 400} with the reason; a success answers {@code 200} with a
   * JSON result.
   *
   * <p>This is the one place where a refused AI is a {@code 503} rather than a silent null: the
   * caller asked explicitly for the model to do something, so "AI is switched off" is the answer,
   * not "nothing happened".
   */
  private void handleAiCommand(HttpExchange exchange) throws IOException {
    if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
      sendError(exchange, 405, "POST required");
      return;
    }
    com.github.cc11001100.weavergirl.api.ai.AiControlService service = aiControl();
    if (service == null || !service.isEnabled()) {
      sendError(exchange, 503, "AI control is not enabled (set aiEnabled=true and aiEndpoint)");
      return;
    }
    String body = readRequestBody(exchange);
    String instruction = requestField(body, "instruction");
    if (instruction == null || instruction.trim().isEmpty()) {
      sendError(exchange, 400, "missing 'instruction'");
      return;
    }
    com.github.cc11001100.weavergirl.api.ai.AiControlService.Result result =
        service.handle(instruction);
    StringBuilder json = new StringBuilder("{");
    json.append("\"success\":").append(result.isSuccess()).append(",");
    json.append("\"action\":\"").append(esc(result.getAction())).append("\",");
    json.append("\"summary\":\"").append(esc(result.getSummary())).append("\",");
    json.append("\"detail\":\"").append(esc(result.getDetail())).append("\",");
    json.append("\"error\":\"").append(esc(result.getError())).append("\"");
    json.append("}");
    // The body is the same shape on success and failure (a caller parses one envelope); only the
    // HTTP status distinguishes them, so a failed action is a 400 carrying the reason.
    sendJsonWithStatus(exchange, result.isSuccess() ? 200 : 400, json.toString());
  }

  /**
   * Handles {@code GET /ai/state} and {@code POST /ai/state}: report or flip the process-wide AI
   * switch. Only the switch is exposed here — the base is installed and uninstalled by the
   * capability plugin, not by an HTTP caller — so a deployment can stop model spend at runtime and
   * resume it, and nothing else about the installation changes.
   */
  private void handleAiState(HttpExchange exchange) throws IOException {
    if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
      StringBuilder json = new StringBuilder("{");
      json.append("\"enabled\":").append(com.github.cc11001100.weavergirl.api.ai.AiServices.isEnabled());
      json.append(",\"propagateContext\":")
          .append(com.github.cc11001100.weavergirl.api.ai.AiServices.isContextPropagation());
      json.append("}");
      sendJson(exchange, json.toString());
      return;
    }
    if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
      sendError(exchange, 405, "GET or POST required");
      return;
    }
    String body = readRequestBody(exchange);
    // requestField only reads a JSON *string* value; this body carries a boolean literal.
    Boolean requested = jsonBoolean(body, "enabled");
    if (requested == null) {
      sendError(exchange, 400, "missing or invalid 'enabled' (true|false)");
      return;
    }
    com.github.cc11001100.weavergirl.api.ai.AiServices.setEnabled(requested);
    StringBuilder json = new StringBuilder("{");
    json.append("\"enabled\":").append(requested);
    json.append("}");
    sendJson(exchange, json.toString());
  }

  /**
   * The boolean literal at {@code "key"} in a small JSON body ({@code "enabled":true}), or null
   * when it is missing or not a boolean. The string-valued {@code requestField} is not usable here:
   * this endpoint's body carries a bare literal.
   */
  private static Boolean jsonBoolean(String body, String key) {
    if (body == null) {
      return null;
    }
    String quotedKey = "\"" + key + "\"";
    int keyAt = body.indexOf(quotedKey);
    if (keyAt < 0) {
      return null;
    }
    int colon = body.indexOf(':', keyAt + quotedKey.length());
    if (colon < 0) {
      return null;
    }
    int i = colon + 1;
    while (i < body.length() && Character.isWhitespace(body.charAt(i))) {
      i++;
    }
    if (body.startsWith("true", i)) {
      return Boolean.TRUE;
    }
    if (body.startsWith("false", i)) {
      return Boolean.FALSE;
    }
    return null;
  }

  /** The first registered AI control service, or null when the capability is not loaded. */
  private com.github.cc11001100.weavergirl.api.ai.AiControlService aiControl() {
    java.util.List<com.github.cc11001100.weavergirl.api.ai.AiControlService> services =
        com.github.cc11001100.weavergirl.api.plugin.PluginServices.get(
            com.github.cc11001100.weavergirl.api.ai.AiControlService.class);
    return services.isEmpty() ? null : services.get(0);
  }

  /** Reads the request body as UTF-8 text; bounded so a large upload cannot exhaust a handler. */
  private static String readRequestBody(HttpExchange exchange) throws IOException {
    try (InputStream in = exchange.getRequestBody()) {
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      byte[] buffer = new byte[2048];
      int read;
      int total = 0;
      while ((read = in.read(buffer)) != -1) {
        total += read;
        if (total > 1 << 20) {
          break;
        }
        out.write(buffer, 0, read);
      }
      return out.toString("UTF-8");
    }
  }

  /**
   * Reads a top-level string field from a JSON body using the same positional scan the AI client
   * uses. Not a general JSON parser: the body is {@code {"instruction":"..."}}.
   */
  private static String requestField(String body, String key) {
    if (body == null) {
      return null;
    }
    String quotedKey = "\"" + key + "\"";
    int keyAt = body.indexOf(quotedKey);
    if (keyAt < 0) {
      return null;
    }
    int colon = body.indexOf(':', keyAt + quotedKey.length());
    if (colon < 0) {
      return null;
    }
    int i = colon + 1;
    while (i < body.length() && Character.isWhitespace(body.charAt(i))) {
      i++;
    }
    if (i < body.length() && body.charAt(i) == '"') {
      return readJsonString(body, i);
    }
    return null;
  }

  /** Reads a JSON string value starting at {@code startQuote}; tolerant, never throws. */
  private static String readJsonString(String source, int startQuote) {
    StringBuilder out = new StringBuilder();
    int i = startQuote + 1;
    while (i < source.length()) {
      char c = source.charAt(i);
      if (c == '"') {
        return out.toString();
      }
      if (c == '\\' && i + 1 < source.length()) {
        char next = source.charAt(i + 1);
        switch (next) {
          case 'n':
            out.append('\n');
            break;
          case 't':
            out.append('\t');
            break;
          case 'r':
            out.append('\r');
            break;
          case '"':
          case '\\':
          case '/':
            out.append(next);
            break;
          case 'u':
            if (i + 5 < source.length()) {
              try {
                out.append((char) Integer.parseInt(source.substring(i + 2, i + 6), 16));
                i += 6;
                continue;
              } catch (NumberFormatException notHex) {
                out.append("\\u");
              }
            } else {
              out.append("\\u");
            }
            i += 2;
            continue;
          default:
            out.append(next);
        }
        i += 2;
        continue;
      }
      out.append(c);
      i++;
    }
    return out.toString();
  }

  /** Sends a JSON error envelope with the given status. */
  private void sendError(HttpExchange exchange, int status, String message) throws IOException {
    byte[] bytes =
        ("{\"error\":\"" + esc(message) + "\"}").getBytes("UTF-8");
    exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    exchange.sendResponseHeaders(status, bytes.length);
    try (OutputStream os = exchange.getResponseBody()) {
      os.write(bytes);
    }
  }

  /** Sends a JSON body with a caller-chosen status (200 for success, 400 for a refused action). */
  private void sendJsonWithStatus(HttpExchange exchange, int status, String json)
      throws IOException {
    byte[] bytes = json.getBytes("UTF-8");
    exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    exchange.sendResponseHeaders(status, bytes.length);
    try (OutputStream os = exchange.getResponseBody()) {
      os.write(bytes);
    }
  }

  // ===== Helpers =====
  private void sendJson(HttpExchange exchange, String json) throws IOException {
    byte[] bytes = json.getBytes("UTF-8");
    exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    exchange.sendResponseHeaders(200, bytes.length);
    try (OutputStream os = exchange.getResponseBody()) {
      os.write(bytes);
    }
  }

  private void sendText(HttpExchange exchange, String text) throws IOException {
    byte[] bytes = text.getBytes("UTF-8");
    exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
    exchange.sendResponseHeaders(200, bytes.length);
    try (OutputStream os = exchange.getResponseBody()) {
      os.write(bytes);
    }
  }

  private static String esc(String s) {
    if (s == null) return "";
    return s.replace("\\", "\\\\").replace("\"", "\\\"");
  }
}
