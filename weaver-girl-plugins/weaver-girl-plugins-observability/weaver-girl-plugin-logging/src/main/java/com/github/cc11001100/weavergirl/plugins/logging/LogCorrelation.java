package com.github.cc11001100.weavergirl.plugins.logging;

import com.github.cc11001100.weavergirl.api.context.MdcAvailability;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/**
 * Injects the active trace context into whatever the logging backend actually reads, resolved
 * reflectively so the plugin carries no dependency on either backend.
 *
 * <p>Two backends matter, and they read different storage:
 *
 * <ul>
 *   <li><b>SLF4J MDC</b> (Logback, log4j-slf4j2-impl, …) — {@code org.slf4j.MDC}. Present whenever
 *       slf4j-api is on the application classpath.
 *   <li><b>Log4j2 ThreadContext</b> — {@code org.apache.logging.log4j.ThreadContext}, which is
 *       <em>not</em> backed by the SLF4J MDC unless log4j-slf4j2-impl is the binding. A Log4j2
 *       application that logs through the Log4j2 API directly sees only ThreadContext.
 * </ul>
 *
 * <p>Neither is a compile dependency: the methods are looked up once, at class-initialisation time.
 * When the backend is absent, the corresponding accessor is null and every operation on it is a
 * no-op, so the plugin loads and unloads cleanly on an application with no logging backend at all.
 *
 * <p>One instance is created per plugin instance and discarded with it — there is no static cache
 * keyed by class loader, which is what would otherwise pin a backend jar after an unload.
 *
 * @since 1.0.0
 */
final class LogCorrelation {

  /** Keys always written when present in the context, independent of {@code mdcKeys}. */
  static final String TRACE_ID_KEY = "traceId";

  /** @see #TRACE_ID_KEY */
  static final String SPAN_ID_KEY = "spanId";

  /**
   * Whether the application's SLF4J MDC was proven usable. Values are written and read through
   * {@link MdcAvailability} directly: it is the API's single reflective handle to the application's
   * MDC, and the plugin must not hold its own {@code org.slf4j} class reference (a shaded capability
   * jar resolves that to the agent's relocated copy, which the application never reads).
   */
  private final boolean slf4jBackend;

  private final Method log4j2Put;
  private final Method log4j2Remove;

  LogCorrelation() {
    this(LogCorrelation.class.getClassLoader());
  }

  /**
   * @param loader the loader to resolve the Log4j2 backend through — the plugin's own, so the same
   *     chain the agent loaded the plugin from. The SLF4J backend is not resolved here: MDC access
   *     goes through {@link MdcAvailability}, which lives in the API on the system loader and
   *     reflects into the application's real {@code org.slf4j.MDC}. A capability jar is shaded, so
   *     the {@code org.slf4j} this class can see is the agent's relocated copy and writing there
   *     would be invisible to the application's log lines.
   */
  LogCorrelation(ClassLoader loader) {
    // The availability probe already proved put/get/remove work on the application's MDC.
    this.slf4jBackend = MdcAvailability.isAvailable();

    Method threadContextPut = null;
    Method threadContextRemove = null;
    try {
      Class<?> threadContext =
          Class.forName("org.apache.logging.log4j.ThreadContext", true, loader);
      threadContextPut = threadContext.getMethod("put", String.class, String.class);
      threadContextRemove = threadContext.getMethod("remove", String.class);
    } catch (Throwable ignored) {
      threadContextPut = null;
      threadContextRemove = null;
    }
    this.log4j2Put = threadContextPut;
    this.log4j2Remove = threadContextRemove;
  }

  /** Whether SLF4J MDC is present and usable. */
  boolean slf4jAvailable() {
    return slf4jBackend;
  }

  /** Whether Log4j2's {@code ThreadContext} is present and usable. */
  boolean log4j2Available() {
    return log4j2Put != null;
  }

  /** Whether at least one backend is present; when false, nothing is worth weaving. */
  boolean anyBackendAvailable() {
    return slf4jAvailable() || log4j2Available();
  }

  /**
   * Writes {@code entries} into every available backend, returning what was there before so {@link
   * #restore(Map)} can put it back.
   *
   * <p>The snapshot is taken per key and per backend: a key that had no value is recorded as
   * {@code null} and removed on restore, so this never leaks a trace id into the next call on the
   * same thread.
   *
   * @param entries key to value; entries with a null or empty value are skipped
   * @return the previous values, keyed by backends-prefixed key, or an empty map when there is
   *     nothing to restore
   */
  Map<String, String> inject(Map<String, String> entries) {
    if (entries == null || entries.isEmpty()) {
      return java.util.Collections.emptyMap();
    }
    Map<String, String> previous = new HashMap<String, String>(entries.size() * 2);
    for (Map.Entry<String, String> entry : entries.entrySet()) {
      String key = entry.getKey();
      String value = entry.getValue();
      if (key == null || key.isEmpty() || value == null || value.isEmpty()) {
        continue;
      }
      if (slf4jBackend) {
        previous.put(slf4jKey(key), MdcAvailability.get(key));
        MdcAvailability.put(key, value);
      }
      if (log4j2Available()) {
        previous.put(log4j2Key(key), getLog4j2(key));
        invoke(log4j2Put, key, value);
      }
    }
    return previous;
  }

  /**
   * Restores the state captured by {@link #inject(Map)}: a key that had a value gets it back, a key
   * that had none is removed.
   */
  void restore(Map<String, String> previous) {
    if (previous == null || previous.isEmpty()) {
      return;
    }
    for (Map.Entry<String, String> entry : previous.entrySet()) {
      String stored = entry.getKey();
      String value = entry.getValue();
      if (stored.startsWith("slf4j:")) {
        String key = stored.substring("slf4j:".length());
        if (value == null) {
          MdcAvailability.remove(key);
        } else {
          MdcAvailability.put(key, value);
        }
      } else if (stored.startsWith("log4j2:")) {
        String key = stored.substring("log4j2:".length());
        if (value == null) {
          invoke(log4j2Remove, key);
        } else {
          invoke(log4j2Put, key, value);
        }
      }
    }
  }

  private static String slf4jKey(String key) {
    return "slf4j:" + key;
  }

  private static String log4j2Key(String key) {
    return "log4j2:" + key;
  }

  private String getLog4j2(String key) {
    try {
      Method get =
          Class.forName(
                  "org.apache.logging.log4j.ThreadContext",
                  false,
                  LogCorrelation.class.getClassLoader())
              .getMethod("get", String.class);
      Object value = get.invoke(null, key);
      return value == null ? null : value.toString();
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static void invoke(Method method, Object... arguments) {
    if (method == null) {
      return;
    }
    try {
      method.invoke(null, arguments);
    } catch (Throwable ignored) {
      // A backend that throws must never break the intercepted method.
    }
  }
}
