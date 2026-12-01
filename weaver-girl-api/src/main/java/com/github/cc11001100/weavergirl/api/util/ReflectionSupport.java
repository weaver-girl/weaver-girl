package com.github.cc11001100.weavergirl.api.util;

import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cached, failure-tolerant reflective lookup for instrumented-type reflection.
 *
 * <p>Instrumentation plugins match target classes by name and then poke at them reflectively
 * ({@code request.getClass().getMethod("url")}) because they do not compile against the library.
 * Two things make that fragile and slow on the interception path:
 *
 * <ul>
 *   <li>{@code Class#getMethod} walks the type hierarchy and allocates on every call, so doing it
 *       per intercepted invocation is a real cost;
 *   <li>a library upgrade that renames a method, or a type that does not have it, throws
 *       {@link NoSuchMethodException} right in the handler.
 * </ul>
 *
 * <p>This resolves a method once per (type, name, parameter-types) and caches it, and returns
 * {@code null} instead of throwing when it is absent — so a plugin can degrade (extract nothing)
 * rather than fail. It is not a compatibility check (OpenTelemetry's muzzle does that at build
 * time); it only makes the runtime lookup cheap and total.
 *
 * @since 1.0.0
 */
public final class ReflectionSupport {

  private static final ConcurrentHashMap<Key, Method> METHODS = new ConcurrentHashMap<>();
  /** Sentinel for "looked up, not found", so a missing method is not re-probed every call. */
  private static final Method ABSENT = absentMarker();

  private ReflectionSupport() {}

  /**
   * Resolve {@code type}'s public method {@code name} with the given parameter types, cached.
   *
   * @param type the type to look on; its public methods (including inherited ones) are considered
   * @param name the method name
   * @param parameterTypes the parameter types, or empty for a no-arg method
   * @return the method, or {@code null} when the type does not have it (never throws)
   */
  public static Method method(Class<?> type, String name, Class<?>... parameterTypes) {
    if (type == null || name == null) {
      return null;
    }
    Key key = new Key(type, name, parameterTypes);
    Method cached = METHODS.get(key);
    if (cached != null) {
      return cached == ABSENT ? null : cached;
    }
    Method resolved;
    try {
      resolved = type.getMethod(name, parameterTypes);
    } catch (NoSuchMethodException | SecurityException notFound) {
      resolved = null;
    }
    METHODS.putIfAbsent(key, resolved == null ? ABSENT : resolved);
    return resolved;
  }

  /**
   * Invoke {@code method} on {@code target} with {@code args}, returning {@code null} on any failure
   * and marking it accessible first. The point is that a handler never has to wrap a reflective
   * {@code getMethod}/{@code invoke} pair in its own try/catch just to survive.
   *
   * @param method a method previously obtained from {@link #method}
   * @param target the receiver
   * @param args the arguments
   * @return the result, or {@code null} when the call failed
   */
  public static Object invokeQuietly(Method method, Object target, Object... args) {
    if (method == null || target == null) {
      return null;
    }
    try {
      method.setAccessible(true);
      return method.invoke(target, args);
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static Method absentMarker() {
    try {
      return ReflectionSupport.class.getDeclaredMethod("absentMarker");
    } catch (NoSuchMethodException impossible) {
      throw new AssertionError(impossible);
    }
  }

  private static final class Key {
    private final Class<?> type;
    private final String name;
    private final Class<?>[] parameterTypes;
    private final int hash;

    Key(Class<?> type, String name, Class<?>[] parameterTypes) {
      this.type = type;
      this.name = name;
      this.parameterTypes = parameterTypes;
      this.hash = (type.getName().hashCode() * 31 + name.hashCode()) * 31
          + java.util.Arrays.hashCode(parameterTypes);
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      }
      if (!(other instanceof Key)) {
        return false;
      }
      Key that = (Key) other;
      return hash == that.hash
          && type == that.type
          && name.equals(that.name)
          && java.util.Arrays.equals(parameterTypes, that.parameterTypes);
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }
}
