package com.github.cc11001100.weavergirl.weave;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The Java side of the native hook layer: rules keyed by method identity, and the entry/exit
 * protocol a native dispatcher calls back into.
 *
 * <p>A native method has no bytecode to weave, so it is observed from the other side: the JVM's
 * {@code NativeMethodBind} event hands the layer the address the method will execute at, and the
 * layer replaces that address with a dispatcher of its own (the {@code weaver-girl-weave-native}
 * module's libffi closure). The dispatcher calls {@link #enter} before the real implementation,
 * lets it run, then calls {@link #exit} with the result or the exception.
 *
 * <p>Everything here follows the same contract the woven hooks follow: never throw, never change
 * what the target does unless a hook asked for it. A failing hook leaves the native call exactly
 * as it would have been.
 *
 * <p><b>Registration must happen before the method binds.</b> The JVMTI event fires when a native
 * method is first bound — at {@code System.load} of the library that owns it, or on its first call.
 * A native method bound before this layer was installed (most of the JDK's own natives, bound
 * during VM startup) never produces another event, so it cannot be intercepted here. App and
 * library natives, loaded after the agent starts, are always interceptable.
 *
 * @since 1.0.0
 */
public final class NativeHookRegistry {

  /** One native method's hook. */
  public interface NativeCallHook {
    /**
     * Called before the native implementation runs.
     *
     * @param owner the declaring class's internal name
     * @param name the method name
     * @param descriptor the method's JVM descriptor
     * @param arguments the boxed arguments
     * @param target the receiver, or null for a static method
     * @return the value handed to {@link #exit}, or {@link #skip} to bypass the implementation
     */
    Object enter(String owner, String name, String descriptor, Object[] arguments, Object target);

    /**
     * Called after the implementation returned or threw.
     *
     * @param carried what {@link #enter} returned
     * @param returned the boxed return value, or null for void
     * @param thrown the exception that left the implementation, or null
     * @return {@code [throwable, returnValue]} the caller must see
     */
    Object[] exit(Object carried, Object returned, Throwable thrown);
  }

  /** The object a hook returns from {@link NativeCallHook#enter} to bypass the implementation. */
  public static final Object SKIP = new Object() {
    @Override
    public String toString() {
      return "NativeHookRegistry.SKIP";
    }
  };

  /**
   * Marks the result of a skipped native call's exit as "no return value supplied": the caller
   * gets the type's default.
   */
  public static final Object NO_VALUE = new Object() {
    @Override
    public String toString() {
      return "NativeHookRegistry.NO_VALUE";
    }
  };

  /** Which native method an id refers to. */
  private static final class Rule {
    final String owner;
    final String name;
    final String descriptor;
    final NativeCallHook hook;

    Rule(String owner, String name, String descriptor, NativeCallHook hook) {
      this.owner = owner;
      this.name = name;
      this.descriptor = descriptor;
      this.hook = hook;
    }
  }

  private static final AtomicLong IDS = new AtomicLong(1);
  private static final ConcurrentHashMap<Long, Rule> RULES = new ConcurrentHashMap<>();
  /**
   * Bumped on every registration or removal, so a native dispatcher knows to re-resolve its rule.
   * One volatile read per call when nothing changed.
   */
  private static volatile long version;

  private NativeHookRegistry() {}

  /**
   * Registers a hook for one native method. The id is what the dispatcher passes back.
   *
   * @param ownerInternalName the declaring class's internal name ({@code com/example/Foo})
   * @param methodName the method name
   * @param descriptor the method's JVM descriptor, or null for any overload
   * @param hook the hook to call
   * @return the id, to pass to {@link #unregister}
   */
  public static long register(
      String ownerInternalName, String methodName, String descriptor, NativeCallHook hook) {
    long id = IDS.getAndIncrement();
    RULES.put(
        id,
        new Rule(ownerInternalName, methodName, descriptor == null ? "" : descriptor, hook));
    version++;
    return id;
  }

  /** Removes a registration; an already-bound method keeps its dispatcher. */
  public static void unregister(long id) {
    if (RULES.remove(id) != null) {
      version++;
    }
  }

  /** Removes every registration. */
  public static void clear() {
    RULES.clear();
    version++;
  }

  /**
   * The registration generation the native dispatchers check before re-resolving a rule.
   *
   * @return the current version; it changes on every register/unregister/clear
   */
  public static long version() {
    return version;
  }

  /**
   * Whether {@code value} is the {@link #SKIP} sentinel.
   *
   * @param value a value a hook returned from {@link NativeCallHook#enter}
   * @return true when the implementation must be bypassed
   */
  public static boolean isSkip(Object value) {
    return value == SKIP;
  }

  /** Finds the rule for a method, or -1. */
  private static long find(String owner, String name, String descriptor) {
    for (java.util.Map.Entry<Long, Rule> entry : RULES.entrySet()) {
      Rule rule = entry.getValue();
      if (!rule.owner.equals(owner) || !rule.name.equals(name)) {
        continue;
      }
      if (rule.descriptor.isEmpty() || rule.descriptor.equals(descriptor)) {
        return entry.getKey();
      }
    }
    return -1L;
  }

  /**
   * Binds the native method described by {@code owner/name/descriptor} to a rule, returning the id
   * or -1 when no rule wants it.
   *
   * <p>Called by the native dispatcher as the method binds.
   *
   * @param owner the declaring class's internal name
   * @param name the method name
   * @param descriptor the method's JVM descriptor
   * @return the rule id, or -1
   */
  public static long bind(String owner, String name, String descriptor) {
    return find(owner, name, descriptor);
  }

  /**
   * Entry point from the native dispatcher.
   *
   * @param id the rule id from {@link #bind}
   * @param arguments the boxed arguments
   * @param target the receiver, or null
   * @param owner the owner name
   * @param name the method name
   * @param descriptor the descriptor
   * @return the carried state, or {@link #SKIP}
   */
  public static Object enter(
      long id, String owner, String name, String descriptor, Object[] arguments, Object target) {
    Rule rule = RULES.get(id);
    if (rule == null) {
      return null;
    }
    try {
      Object carried = rule.hook.enter(owner, name, descriptor, arguments, target);
      return carried == null ? Boolean.TRUE : carried;
    } catch (Throwable failure) {
      // A broken hook must not change the native call.
      return Boolean.TRUE;
    }
  }

  /**
   * Exit point from the native dispatcher.
   *
   * @param id the rule id
   * @param carried what {@link #enter} returned, or {@link #SKIP}
   * @param returned the boxed return value, or null
   * @param thrown the exception that left the implementation, or null
   * @return {@code [throwable, returnValue]} the caller must see
   */
  public static Object[] exit(long id, Object carried, Object returned, Throwable thrown) {
    Rule rule = RULES.get(id);
    Object[] replaced = {thrown, returned};
    if (rule == null) {
      return replaced;
    }
    try {
      // A null carried means "not observed"; the SKIP sentinel still runs the exit hook, because a
      // skipped call has to report its (supplied or default) result.
      if (carried != null) {
        Object[] answer = rule.hook.exit(carried, returned, thrown);
        if (answer != null) {
          replaced = answer;
        }
      }
    } catch (Throwable ignored) {
      // Same rule: the native call's observable behaviour wins.
    }
    return replaced;
  }
}
