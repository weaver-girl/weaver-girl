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
    }
  }

  private static boolean probe() {
    String probeKey = "_weaver_mdc_probe";
    try {
      Class<?> mdc = Class.forName("org.slf4j.MDC");
      getMethod = mdc.getMethod("get", String.class);
      putMethod = mdc.getMethod("put", String.class, String.class);
      removeMethod = mdc.getMethod("remove", String.class);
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
