package com.github.cc11001100.weavergirl.api.probe;

/**
 * Receives the classes a class file references, computed from its bytes without loading it.
 *
 * <p>This is the class-level counterpart of {@link InstructionProbe}: it reports once per class
 * rather than once per executed instruction, and the agent computes it from the class file alone —
 * no weaving, no class loading, no execution. It is the primitive behind a reachability question
 * ("which classes can reach {@code java.lang.Runtime}?").
 *
 * <p>Registered through {@code PluginContext#registerClassDependencyListener(ClassDependencyListener)}.
 * A listener runs on the application's class-loading thread, so it must be fast and must not throw.
 *
 * @since 1.0.0
 */
@FunctionalInterface
public interface ClassDependencyListener {

  /**
   * One class's complete dependency set, reported at the end of a scan.
   *
   * @param className the scanned class's dotted name
   * @param dependencies the referenced classes, in dotted form, one {@code kind:className} per
   *     entry (kind is one of {@code SUPER}, {@code NEW}, {@code FIELD}, {@code METHOD},
   *     {@code CONSTANT}, {@code CATCH}, {@code SIGNATURE})
   */
  void onDependencies(String className, java.util.List<String> dependencies);
}
