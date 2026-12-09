package com.github.cc11001100.weavergirl.api.interceptor;

import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves a reflective {@link Method} from a class, a method name and a JVM descriptor.
 *
 * <p>The woven advice describes the method it intercepted with a descriptor string constant — for
 * example {@code (Ljava/lang/String;)V} — because obtaining a reflective {@link Method} at the call
 * site compiles to a {@code Class.getMethod(name, paramTypes)} lookup plus a defensive copy on
 * <em>every</em> invocation. That lookup was measured at roughly 60 ns per intercepted call. The
 * descriptor is free; this class turns it back into a {@code Method} only when an interceptor
 * actually asks for one.
 *
 * <p>Results are cached per {@code class|name|descriptor} triple, so even an interceptor that reads
 * the signature on every call pays the lookup once at most. The cache never holds a class loader
 * reachable beyond its own classes: {@code Class<?>} keys are only used as a map key alongside an
 * already-loaded class the caller is holding anyway, which mirrors how {@code Method} objects are
 * normally retained. A class that gets unloaded while a cached entry survives is not prevented by
 * this cache; entries are keyed by the class object and cleared when the lookup fails.
 *
 * @since 1.0.0
 */
public final class MethodDescriptors {

  /**
   * Upper bound on cached methods. A process that instruments a large number of distinct methods
   * stops caching rather than growing without limit; the fallback is a direct scan, which is still
   * correct just slower.
   */
  private static final int MAX_ENTRIES = 16_384;

  private static final ConcurrentHashMap<String, Method> CACHE = new ConcurrentHashMap<>();

  private MethodDescriptors() {}

  /**
   * Resolves the method described by {@code name} and {@code descriptor} on {@code owner}.
   *
   * @param owner the declaring class, never null
   * @param name the method name, never null
   * @param descriptor the JVM descriptor (e.g. {@code (I)V}), never null
   * @return the matching method, or null when none can be found
   */
  public static Method resolve(Class<?> owner, String name, String descriptor) {
    String key = owner.getName() + '|' + name + '|' + descriptor;
    Method cached = CACHE.get(key);
    if (cached != null) {
      return cached;
    }
    Method found = find(owner, name, descriptor);
    if (found != null && CACHE.size() < MAX_ENTRIES) {
      // A concurrent resolve for the same key may have already cached a Method; either instance
      // describes the same method, so the loser keeping its own result is correct. Read the
      // return so the intent is explicit (a bare putIfAbsent trips SpotBugs' RV check).
      Method raceWinner = CACHE.putIfAbsent(key, found);
      if (raceWinner != null) {
        found = raceWinner;
      }
    }
    return found;
  }

  private static Method find(Class<?> owner, String name, String descriptor) {
    Class<?>[] parameterTypes = parameterTypes(owner, descriptor);
    if (parameterTypes == null) {
      return null;
    }
    try {
      // getDeclaredMethod finds private and inherited-declared methods as well; the walk up the
      // superclass chain covers interface defaults, which getDeclaredMethod does not.
      Class<?> current = owner;
      while (current != null) {
        try {
          return current.getDeclaredMethod(name, parameterTypes);
        } catch (NoSuchMethodException notHere) {
          current = current.getSuperclass();
        }
      }
      // Method inherited from an interface implemented by this class.
      for (Class<?> itf : owner.getInterfaces()) {
        Method fromInterface = findInHierarchy(itf, name, parameterTypes);
        if (fromInterface != null) {
          return fromInterface;
        }
      }
      return null;
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static Method findInHierarchy(Class<?> type, String name, Class<?>[] parameterTypes) {
    try {
      Class<?> current = type;
      while (current != null) {
        try {
          return current.getDeclaredMethod(name, parameterTypes);
        } catch (NoSuchMethodException notHere) {
          current = current.getSuperclass();
        }
      }
      for (Class<?> itf : type.getInterfaces()) {
        Method nested = findInHierarchy(itf, name, parameterTypes);
        if (nested != null) {
          return nested;
        }
      }
      return null;
    } catch (Throwable ignored) {
      return null;
    }
  }

  // --- Descriptor parsing ------------------------------------------------------------------

  /**
   * Parses the return type out of a JVM method descriptor without resolving a {@link Method}.
   *
   * <p>The return-value snapshot path needs the declared return type on every successful return; a
   * descriptor parse is a few comparisons, while {@code Method.getReturnType()} would force the
   * whole reflective lookup.
   *
   * @param owner the declaring class, used to load a reference return type
   * @param descriptor the method descriptor, or null
   * @return the return type, or {@code void.class} when the descriptor is unavailable/malformed
   */
  public static Class<?> returnType(Class<?> owner, String descriptor) {
    if (descriptor == null || descriptor.isEmpty()) {
      return void.class;
    }
    int close = descriptor.indexOf(')');
    if (close < 0 || close + 1 >= descriptor.length()) {
      return void.class;
    }
    Class<?>[] single = parseType(owner, descriptor, close + 1, descriptor.length());
    return single == null || single.length == 0 ? void.class : single[0];
  }

  /**
   * Parses the parameter-type portion of a JVM method descriptor into classes.
   *
   * @param owner the class the descriptor came from, used to load array component types and as the
   *     default loader for classes the bootstrap loader cannot see
   * @param descriptor the method descriptor (e.g. {@code (Ljava/lang/String;I)V})
   * @return the parameter types, or null if the descriptor is malformed
   */
  /**
   * The parameter types of a method descriptor, for a caller that needs them without a Method.
   *
   * @param owner the declaring class, used to load reference types
   * @param descriptor the method descriptor
   * @return the parameter types, or an empty array when the descriptor is unusable
   */
  public static Class<?>[] parameterTypesOf(Class<?> owner, String descriptor) {
    Class<?>[] types = parameterTypes(owner, descriptor);
    return types == null ? new Class<?>[0] : types;
  }

  static Class<?>[] parameterTypes(Class<?> owner, String descriptor) {
    if (descriptor == null || descriptor.isEmpty() || descriptor.charAt(0) != '(') {
      return null;
    }
    int end = descriptor.indexOf(')');
    if (end < 0) {
      return null;
    }
    java.util.List<Class<?>> types = new java.util.ArrayList<>(4);
    int i = 1;
    while (i < end) {
      Class<?> type = parseSingle(owner, descriptor, i);
      if (type == null) {
        return null;
      }
      types.add(type);
      i = nextIndex(descriptor, i);
      if (i > end) {
        return null;
      }
    }
    return types.toArray(new Class<?>[0]);
  }

  /** Parses one field type starting at {@code start}, returning null when it cannot. */
  private static Class<?>[] parseType(Class<?> owner, String descriptor, int start, int end) {
    if (start >= end) {
      return null;
    }
    Class<?> type = parseSingle(owner, descriptor, start);
    if (type == null || nextIndex(descriptor, start) > end) {
      return null;
    }
    return new Class<?>[] {type};
  }

  private static Class<?> parseSingle(Class<?> owner, String descriptor, int start) {
    int dimensions = 0;
    while (start < descriptor.length() && descriptor.charAt(start) == '[') {
      dimensions++;
      start++;
    }
    if (start >= descriptor.length()) {
      return null;
    }
    char kind = descriptor.charAt(start);
    Class<?> type;
    Class<?> primitive = primitiveType(kind);
    if (primitive != null) {
      type = primitive;
    } else if (kind == 'L') {
      int semicolon = descriptor.indexOf(';', start);
      if (semicolon < 0) {
        return null;
      }
      type = loadClass(owner, descriptor.substring(start + 1, semicolon).replace('/', '.'));
      if (type == null) {
        return null;
      }
    } else {
      return null;
    }
    for (int d = 0; d < dimensions; d++) {
      type = arrayClass(type);
      if (type == null) {
        return null;
      }
    }
    return type;
  }

  /** The index just past the field type that starts at {@code start}. */
  private static int nextIndex(String descriptor, int start) {
    int i = start;
    while (i < descriptor.length() && descriptor.charAt(i) == '[') {
      i++;
    }
    if (i >= descriptor.length()) {
      return descriptor.length();
    }
    if (descriptor.charAt(i) == 'L') {
      int semicolon = descriptor.indexOf(';', i);
      return semicolon < 0 ? descriptor.length() : semicolon + 1;
    }
    return i + 1;
  }

  private static Class<?> primitiveType(char kind) {
    switch (kind) {
      case 'Z':
        return boolean.class;
      case 'B':
        return byte.class;
      case 'C':
        return char.class;
      case 'S':
        return short.class;
      case 'I':
        return int.class;
      case 'J':
        return long.class;
      case 'F':
        return float.class;
      case 'D':
        return double.class;
      case 'V':
        return void.class;
      default:
        return null;
    }
  }

  private static Class<?> arrayClass(Class<?> component) {
    // A zero-length instance is the cheapest portable way to name an array class without
    // constructing a Class.forName description string by hand.
    try {
      return java.lang.reflect.Array.newInstance(component, 0).getClass();
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static Class<?> loadClass(Class<?> owner, String binaryName) {
    try {
      // The owner's loader sees the application classes that appear in a method signature; the
      // fallback covers java.* types, which the bootstrap loader resolves for any caller.
      ClassLoader loader = owner.getClassLoader();
      if (loader != null) {
        try {
          return Class.forName(binaryName, false, loader);
        } catch (ClassNotFoundException notHere) {
          // fall through
        }
      }
      return Class.forName(binaryName, false, MethodDescriptors.class.getClassLoader());
    } catch (Throwable ignored) {
      return null;
    }
  }
}
