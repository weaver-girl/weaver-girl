package com.github.cc11001100.weavergirl.core;

import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Stores per-instance state for pertarget/perthis advice.
 *
 * <p>This is a simple identity-based map from target object to an opaque per-instance context object.
 * The framework does not prescribe the contents of the context; interceptors may attach arbitrary
 * state via {@link MethodInvocation#getPerInstance()} / {@link MethodInvocation#setPerInstance(Object)}.
 *
 * <p>Keys are <strong>weak and identity-based</strong>: the store does not keep the target alive,
 * so an instance-bound pointcut over short-lived objects (one per request, one per message) does
 * not pin every one of them until the JVM exits. Entries disappear once the target is unreachable.
 * Explicit {@link #remove(Object)} is still useful to drop state promptly when an object's lifetime
 * is known; {@code clear()} covers tests and shutdown.
 *
 * @since 1.0.0
 */
public class PerInstanceStore {

  /** Reclaimed weak keys are purged from here on the next write. */
  private static final ReferenceQueue<Object> COLLECTED = new ReferenceQueue<>();

  private static final ConcurrentHashMap<IdentityWeakKey, Object> STORE =
      new ConcurrentHashMap<>();

  private PerInstanceStore() {}

  /**
   * Get or create the per-instance context for the given target object.
   *
   * <p>If no entry exists yet, a new {@link PerInstanceContext} is created and stored.
   *
   * @param target the target instance, may be null for static targets
   * @return the per-instance context, never null
   */
  public static Object getOrCreate(Object target) {
    if (target == null) {
      return null;
    }
    // A key that maps the weak reference to identity semantics: two lookups of the same live object
    // are equal, but two objects that override equals() are still distinct keys.
    IdentityWeakKey key = new IdentityWeakKey(target, COLLECTED);
    Object context = STORE.get(key);
    if (context != null) {
      return context;
    }
    purgeCollected();
    Object created = new PerInstanceContext();
    Object existing = STORE.putIfAbsent(key, created);
    return existing != null ? existing : created;
  }

  /**
   * Remove the per-instance context for the given target object.
   *
   * <p>This is primarily useful for cleanup in tests or when an object is known to be discarded.
   *
   * @param target the target instance
   * @since 2.0.0
   */
  public static void remove(Object target) {
    if (target != null) {
      STORE.remove(new IdentityWeakKey(target, COLLECTED));
    }
  }

  /**
   * Remove all per-instance contexts.
   *
   * <p>This is primarily for testing and shutdown cleanup.
   *
   * @since 2.0.0
   */
  public static void clear() {
    STORE.clear();
  }

  /** Number of live entries; tests use it to prove a collected target no longer occupies a slot. */
  static int size() {
    purgeCollected();
    return STORE.size();
  }

  private static void purgeCollected() {
    Object ref;
    while ((ref = COLLECTED.poll()) != null) {
      STORE.remove(ref);
    }
  }

  /**
   * A weak reference to the target that compares by identity, so the map never conflates two
   * distinct objects that happen to implement {@code equals()}.
   */
  private static final class IdentityWeakKey extends WeakReference<Object> {
    private final int hash;

    IdentityWeakKey(Object referent, ReferenceQueue<Object> queue) {
      super(referent, queue);
      this.hash = System.identityHashCode(referent);
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      }
      if (!(other instanceof IdentityWeakKey)) {
        return false;
      }
      Object mine = get();
      Object theirs = ((IdentityWeakKey) other).get();
      // A cleared referent equals only itself; two live referents equal by identity.
      return mine != null && mine == theirs;
    }
  }

  /**
   * Simple marker context for per-instance state.
   *
   * <p>Interceptors may cast the object returned by {@link MethodInvocation#getPerInstance()} to this
   * type and attach fields, or they may use a custom class. The framework does not depend on the
   * concrete type.
   */
  public static final class PerInstanceContext {
    private PerInstanceContext() {}
  }
}
