package com.github.cc11001100.weavergirl.plugins.trace;

import com.github.cc11001100.weavergirl.api.context.GlobalContext;
import com.github.cc11001100.weavergirl.api.context.MdcAvailability;
import com.github.cc11001100.weavergirl.api.context.ThreadContext;
import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.api.event.InterceptorEventPublisher;
import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.plugin.AbstractPlugin;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Trace correlation plugin. Generates a unique traceId at entry points and propagates it via
 * ThreadContext. Integrates with SLF4J MDC for automatic traceId inclusion in log messages.
 *
 * <p>The per-process trace counter is held in {@link GlobalContext} (key {@code "trace.counter"})
 * rather than a static field, so it is observable via the global context bus and shares the same
 * lifecycle as any other process- wide state.
 *
 * <p>Configuration:
 *
 * <ul>
 *   <li>{@code headerName} — HTTP header name for trace propagation (default: X-Trace-Id)
 *   <li>{@code entryPointPattern} — Regex for entry point class names (default: application
 *       classes whose simple name ends with Servlet, Controller, or Filter). JDK, servlet-API,
 *       Jetty, and H2 classes are excluded: a bare {@code .*Filter$} also matches {@code
 *       org.h2.table.TableFilter}, and weaving every method of that class (or of {@code
 *       javax.servlet.http.HttpServlet}) skips or corrupts the original body.
 *   <li>{@code mdcKey} — MDC key name for traceId (default: traceId)
 *   <li>{@code enabled} — Enable/disable (default: true)
 * </ul>
 */
public class TraceCorrelationPlugin extends AbstractPlugin {

  private static final Logger log = LoggerFactory.getLogger(TraceCorrelationPlugin.class);

  /**
   * Application entry points only. The negative lookahead keeps the servlet API, Jetty's own
   * servlets, and H2's {@code TableFilter} out of an {@code anyMethod} around-advice.
   */
  static final String DEFAULT_ENTRY_POINT_PATTERN =
      "(?!(?:java|javax|jakarta|sun|jdk)\\.|org\\.eclipse\\.jetty\\.|org\\.h2\\.)"
          + ".*(?:Servlet|Controller|Filter)$";

  private String headerName = "X-Trace-Id";
  private String entryPointPattern = DEFAULT_ENTRY_POINT_PATTERN;
  private String mdcKey = "traceId";
  private boolean enabled = true;

  @Override
  public String name() {
    return "trace-correlation";
  }

  @Override
  public void init(PluginContext context) {
    headerName = context.getConfig("headerName", "X-Trace-Id");
    entryPointPattern = context.getConfig("entryPointPattern", DEFAULT_ENTRY_POINT_PATTERN);
    mdcKey = context.getConfig("mdcKey", "traceId");
    enabled = context.getConfigBoolean("enabled", true);
  }

  @Override
  public void registerInterceptors(
      com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry registry) {
    if (!enabled) return;

    // Entry point interceptor — generates traceId
    registry.register(
        interceptClassPattern(entryPointPattern)
            .anyMethod()
            .around(
                inv -> entryPointInterceptor.before(inv), inv -> entryPointInterceptor.after(inv))
            // Two-arg around makes after the exceptional path; bind onException explicitly so the
            // MDC and ThreadContext entries are removed when the request fails.
            .onException(inv -> entryPointInterceptor.onException(inv))
            .priority(1) // highest priority — trace must be set before other plugins
            .build());
  }

  private final Interceptor entryPointInterceptor =
      new Interceptor() {
        @Override
        public void before(MethodInvocation inv) {
          // Generate traceId: timestamp-processId-counter
          // The counter lives in GlobalContext (process-wide blackboard) rather than
          // a static field, so it is observable and shares the global lifecycle.
          long counter =
              GlobalContext.<AtomicLong>computeIfAbsent("trace.counter", k -> new AtomicLong())
                  .incrementAndGet();
          String traceId = System.currentTimeMillis() + "-" + getProcessId() + "-" + counter;
          ThreadContext.put("traceId", traceId);

          // Set MDC for SLF4J integration. Write through MdcAvailability, not the plugin's own
          // slf4j: a capability jar is shaded, so its org.slf4j references resolve to the agent's
          // relocated copy (...shade.org.slf4j) and anything written there is invisible to the
          // application's log lines. MdcAvailability lives in the API on the system loader and
          // reflects into the application's real org.slf4j.MDC.
          MdcAvailability.put(mdcKey, traceId);

          if (log.isDebugEnabled()) {
            log.debug(
                "[TRACE] Started trace: {} for {}.{}",
                traceId,
                inv.getTargetClass().getSimpleName(),
                inv.getMethodName());
          }
          InterceptorEventPublisher.getInstance()
              .publish(
                  InterceptorEvent.builder()
                      .type("trace")
                      .plugin("trace-correlation")
                      .className(inv.getTargetClass().getSimpleName())
                      .methodName(inv.getMethodName())
                      .attribute("traceId", traceId)
                      .build());
        }

        @Override
        public void after(MethodInvocation inv) {
          clearTrace();
        }

        @Override
        public void onException(MethodInvocation inv) {
          clearTrace();
        }

        /** Remove the id from both places it was written; MDC removal goes through the API. */
        private void clearTrace() {
          MdcAvailability.remove(mdcKey);
          ThreadContext.remove("traceId");
        }
      };

  private String getProcessId() {
    try {
      // Java 9+ has ProcessHandle, but we target Java 8
      // Use a simple fallback
      return java.lang.management.ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
    } catch (Exception e) {
      return "0";
    }
  }
}
