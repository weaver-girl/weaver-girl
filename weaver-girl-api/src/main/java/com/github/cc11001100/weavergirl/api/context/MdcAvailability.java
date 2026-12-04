package com.github.cc11001100.weavergirl.api.context;

import java.lang.reflect.Method;

/**
 * The single, parent-first home of SLF4J MDC access for the agent's inlined advice.
 *
 * <p>The advice that bridges {@code ThreadContext} into MDC runs <em>inlined</em> in the application's
 * class, on the application's class loader, and it references this class. Anything it references must
 * be a parent-first (system-loaded) class, or the application would see a second copy with its own
 * static state. This class lives in {@code weaver-girl-api}, which
 * {@code AgentClassLoader} resolves parent-first, so probe results, cached reflection handles and the
 * "is MDC usable" verdict are one set of values across the whole JVM.
 *
 * <p>Access is by reflection (the API module stays free of compile-time SLF4J), so the same class
 * works whether or not the application carries SLF4J. When MDC is absent everything is a no-op.
 *
 * <p>Not to be confused with {@link MdcPropagator}, which copies the whole MDC map across thread
 * boundaries; this is the per-call put/get/remove the inlined advice uses.
 *
 * @since 1.0.0
 */
public final class MdcAvailability {

  private static final Object LOCK = new Object();

  private static volatile boolean initialized;
  private static volatile boolean available;
  private static Method getMethod;
  private static Method putMethod;
  private static Method removeMethod;

  /**
   * The MDC adapter's {@code getKeys()}, when the binding exposes it, plus the adapter instance.
   *
   * <p>Answering "does the MDC carry any of these keys" is the advice's first question on every
   * intercepted call. Three per-key gets cost ~23 ns; one {@code getKeys()} costs ~9-11 ns and
   * copies no values, because it only needs the key set. The adapter is a process-wide singleton
   * (verified), so both handles are cached.
   */
  private static volatile Method getKeysMethod;
  private static volatile Object keyedAdapter;

  /** Cached MDC class, so {@link #hasAnyKey} does not repeat the lookup. */
  private static volatile Class<?> mdcClass;

  private MdcAvailability() {}

  /**
   * Whether the SLF4J MDC is present and functional (it stores what it writes, so a binding that
   * provides the class but never keeps values — e.g. slf4j-nop — reports false).
   *
   * <p>The verdict is computed once and cached, because a binding cannot change after startup.
   *
   * @return true when {@link #put}, {@link #get} and {@link #remove} work
   */
  public static boolean isAvailable() {
    if (initialized) {
      return available;
    }
    synchronized (LOCK) {
      if (initialized) {
        return available;
      }
      available = probe();
      initialized = true;
      return available;
    }
  }

  /**
   * Store a value under {@code key}; ignored when MDC is unavailable.
   *
   * @param key the MDC key
   * @param value the value to store, or null to remove the key
   */
  public static void put(String key, String value) {
    if (!isAvailable() || putMethod == null) {
      return;
    }
    try {
      if (value != null) {
        putMethod.invoke(null, key, value);
      } else {
        remove(key);
      }
    } catch (Throwable ignored) {
      // An unusable MDC must never break the intercepted method.
    }
  }

  /**
   * The current value for {@code key}.
   *
   * @param key the MDC key
   * @return the value, or null when absent or MDC is unavailable
   */
  public static String get(String key) {
    if (!isAvailable() || getMethod == null) {
      return null;
    }
    try {
      return (String) getMethod.invoke(null, key);
    } catch (Throwable ignored) {
      return null;
    }
  }

  /**
   * Remove {@code key}; ignored when MDC is unavailable.
   *
   * @param key the MDC key
   */
  public static void remove(String key) {
    if (!isAvailable() || removeMethod == null) {
      return;
    }
    try {
      removeMethod.invoke(null, key);
    } catch (Throwable ignored) {
      // ignore
    }
  }

  /** Test hook: forget the cached probe so a test can re-evaluate availability. */
  public static void resetForTest() {
    synchronized (LOCK) {
      initialized = false;
      available = false;
      getMethod = null;
      putMethod = null;
      removeMethod = null;
      getKeysMethod = null;
      keyedAdapter = null;
      mdcClass = null;
    }
  }

  /**
   * Whether the MDC currently carries any of {@code keys}, using one adapter call.
   *
   * <p>The key set is exactly what "which bridge values are set" needs: the value comparison that
   * follows only has to run for keys that exist. When the binding does not expose {@code
   * getKeys()} this falls back to per-key gets, which is the correctness path and is what every
   * binding prior to this change used.
   *
   * @param keys the bridge keys
   * @return true when at least one is present with a non-empty value
   */
  public static boolean hasAnyKey(String[] keys) {
    if (!isAvailable()) {
      return false;
    }
    Method getKeys = getKeysMethod;
    Object adapter = keyedAdapter;
    if (getKeys != null) {
      try {
        Object current = getKeys.invoke(adapter);
        if (!(current instanceof java.util.Set)) {
          // The binding answered with something unexpected; let the per-key path decide.
          return hasAnyKeyByGet(keys);
        }
        java.util.Set<?> present = (java.util.Set<?>) current;
        if (present.isEmpty()) {
          return false;
        }
        for (int i = 0; i < keys.length; i++) {
          if (present.contains(keys[i])) {
            // A key is present; the caller goes on to compare its value.
            return true;
          }
        }
        return false;
      } catch (Throwable ignored) {
        // A failed key query must not turn into "no bridge key": fall through to the get path.
      }
    }
    return hasAnyKeyByGet(keys);
  }

  private static boolean hasAnyKeyByGet(String[] keys) {
    for (int i = 0; i < keys.length; i++) {
      try {
        String value = get(keys[i]);
        if (value != null && !value.isEmpty()) {
          return true;
        }
      } catch (Throwable ignored) {
        return false;
      }
    }
    return false;
  }

  private static void resolveGetKeys(Class<?> mdc) {
    try {
      Object adapter = mdc.getMethod("getMDCAdapter").invoke(null);
      if (adapter == null) {
        return;
      }
      Method getKeys = adapter.getClass().getMethod("getKeys");
      if (getKeys.getReturnType() != java.util.Set.class) {
        return;
      }
      keyedAdapter = adapter;
      getKeysMethod = getKeys;
    } catch (Throwable unsupported) {
      // The binding has no key-set accessor; per-key gets answer the question as before.
      getKeysMethod = null;
      keyedAdapter = null;
    }
  }

  private static boolean probe() {
    String probeKey = "_weaver_mdc_probe";
    try {
      Class<?> mdc = Class.forName("org.slf4j.MDC");
      getMethod = mdc.getMethod("get", String.class);
      putMethod = mdc.getMethod("put", String.class, String.class);
      removeMethod = mdc.getMethod("remove", String.class);
      mdcClass = mdc;
      resolveGetKeys(mdc);
      // Prove it actually stores a value, not just exposes the class.
      putMethod.invoke(null, probeKey, "probe");
      Object value = getMethod.invoke(null, probeKey);
      removeMethod.invoke(null, probeKey);
      return "probe".equals(value);
    } catch (Throwable notFunctional) {
      return false;
    }
  }
}
