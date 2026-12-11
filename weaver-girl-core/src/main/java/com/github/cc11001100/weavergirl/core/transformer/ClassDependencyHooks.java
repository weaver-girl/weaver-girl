package com.github.cc11001100.weavergirl.core.transformer;

import com.github.cc11001100.weavergirl.api.probe.ClassDependencyListener;

/**
 * The landing point for {@link ClassDependencyListener} reports computed by
 * {@link com.github.cc11001100.weavergirl.weave.ClassDependencyWeaver}.
 *
 * <p>Public because the extra weaver is invoked from the agent's own transform callback.
 *
 * @since 1.0.0
 */
public final class ClassDependencyHooks {

  private ClassDependencyHooks() {}

  /** Guards the registration list together with the listener array rebuild; never the list itself. */
  private static final Object LOCK = new Object();

  private static volatile ClassDependencyListener[] listeners = new ClassDependencyListener[0];

  /**
   * The listeners, each tagged with the owner that registered it.
   *
   * <p>Process-wide but registered per plugin; keeping the owner lets one plugin withdraw its own
   * listeners without dropping every other plugin's.
   */
  private static final java.util.concurrent.CopyOnWriteArrayList<Registration> REGISTRATIONS =
      new java.util.concurrent.CopyOnWriteArrayList<>();

  /** One registered listener and the owner that registered it. */
  private static final class Registration {
    final Object owner;
    final ClassDependencyListener listener;

    Registration(Object owner, ClassDependencyListener listener) {
      this.owner = owner;
      this.listener = listener;
    }
  }

  /**
   * Replaces the registered listeners.
   *
   * <p>The standalone form, for a host that owns the whole set. A plugin should use
   * {@link #register} / {@link #unregister}.
   *
   * @param next the listeners, or null for none
   */
  public static void setListeners(ClassDependencyListener[] next) {
    REGISTRATIONS.clear();
    if (next != null) {
      for (int i = 0; i < next.length; i++) {
        if (next[i] != null) {
          REGISTRATIONS.add(new Registration(null, next[i]));
        }
      }
    }
    rebuild();
  }

  /**
   * Registers (or replaces) a listener on behalf of {@code owner}.
   *
   * @param owner the registrant (a plugin's context), or null for a standalone host
   * @param listener the listener to register, or null for nothing
   */
  public static void register(Object owner, ClassDependencyListener listener) {
    if (listener == null) {
      return;
    }
    synchronized (LOCK) {
      for (Registration registration : REGISTRATIONS) {
        if (registration.owner == owner && registration.listener == listener) {
          return;
        }
      }
      REGISTRATIONS.add(new Registration(owner, listener));
      rebuild();
    }
  }

  /**
   * Withdraws one listener {@code owner} registered.
   *
   * @param owner the owner that registered it, or null for a standalone host
   * @param listener the listener instance to withdraw
   */
  public static void unregister(Object owner, ClassDependencyListener listener) {
    if (listener == null) {
      return;
    }
    synchronized (LOCK) {
      boolean removed = false;
      for (Registration registration : REGISTRATIONS) {
        if (registration.owner == owner && registration.listener == listener) {
          removed = REGISTRATIONS.remove(registration) || removed;
        }
      }
      if (removed) {
        rebuild();
      }
    }
  }

  /**
   * Withdraws every listener {@code owner} registered, leaving other owners' entries intact.
   *
   * @param owner the owner whose entries to remove
   */
  public static void unregisterAll(Object owner) {
    synchronized (LOCK) {
      boolean removed = false;
      for (Registration registration : REGISTRATIONS) {
        if (registration.owner == owner) {
          removed = REGISTRATIONS.remove(registration) || removed;
        }
      }
      if (removed) {
        rebuild();
      }
    }
  }

  /** Recomputes the dispatch array. */
  private static void rebuild() {
    java.util.List<ClassDependencyListener> live =
        new java.util.ArrayList<>(REGISTRATIONS.size());
    for (Registration registration : REGISTRATIONS) {
      live.add(registration.listener);
    }
    listeners = live.toArray(new ClassDependencyListener[0]);
  }

  /**
   * The listeners currently registered.
   *
   * @return a snapshot, never null
   */
  public static ClassDependencyListener[] listeners() {
    return listeners;
  }

  /**
   * Fans one report out to every listener.
   *
   * @param className the scanned class's dotted name
   * @param dependencies the {@code kind:className} entries, dotted
   */
  public static void onDependencies(String className, java.util.List<String> dependencies) {
    ClassDependencyListener[] current = listeners;
    for (int i = 0; i < current.length; i++) {
      try {
        current[i].onDependencies(className, dependencies);
      } catch (Throwable ignored) {
        // A listener must never abort a transform or a class load.
      }
    }
  }
}
