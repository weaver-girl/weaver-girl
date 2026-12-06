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

  private static volatile ClassDependencyListener[] listeners = new ClassDependencyListener[0];

  /**
   * Replaces the registered listeners.
   *
   * @param next the listeners, or null for none
   */
  public static void setListeners(ClassDependencyListener[] next) {
    listeners = next == null ? new ClassDependencyListener[0] : next.clone();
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
