package com.github.cc11001100.weavergirl.api.taint;

import java.util.ArrayList;
import java.util.List;

/**
 * The exact set of taint classes that must be appended to the bootstrap class loader.
 *
 * <p>Weaving advice into {@code java.lang.String} inlines calls into the bridge; the bootstrap
 * loader is the only loader every JDK class can resolve those calls through, so the bridge has to
 * live there. The classes are copied into a temporary jar and appended with {@code
 * Instrumentation.appendToBootstrapClassLoaderSearch}.
 *
 * <p>Two copies of this list used to exist — one in the agent entry point, one in the core
 * bootstrap — and they drifted: {@code TaintBridge$EmptyScopeStack} was added to one and not the
 * other, which made {@code TaintBridge}'s static initialiser throw {@code NoClassDefFoundError}
 * the moment a request opened a scope. Keep this as the single source of truth; the require-reads
 * test pins it against the classes that actually reference each other.
 *
 * @since 1.0.0
 */
public final class TaintBridgeClasses {

  private TaintBridgeClasses() {}

  private static final String PREFIX = "com/github/cc11001100/weavergirl/api/taint/";

  /**
   * Resource paths (with {@code .class}) of the bridge classes, in the order they are appended.
   *
   * <p>Every entry is either referenced by the inlined advice or by {@link TaintBridge}'s own static
   * initialiser, so a missing one surfaces as a link error on the first request rather than as a
   * quietly disabled capability.
   */
  private static final String[] RESOURCES = {
    PREFIX + "TaintBridge.class",
    PREFIX + "TaintBridge$Range.class",
    PREFIX + "TaintBridge$Scope.class",
    PREFIX + "TaintBridge$SnapshotData.class",
    // STACK's initial value: the ThreadLocal is created in TaintBridge's static init, so this
    // nested class has to be resolvable from the bootstrap loader at the same moment. The same
    // goes for the per-thread counters and the exec-frame deque below.
    PREFIX + "TaintBridge$EmptyScopeStack.class",
    PREFIX + "TaintBridge$PerThreadCounter.class",
    // The cross-thread link table's weak references (CompletableFuture completion values).
    PREFIX + "TaintBridge$WeakKey.class",
    PREFIX + "TaintBridge$WeakValue.class",
    PREFIX + "TaintBridge$ExecFrames.class",
    // The range orders coalesce() sorts with. They were anonymous classes once, which no list
    // could name stably: $1/$2/$3 shift whenever the file gains another anonymous class (the
    // $1 here once did exactly that, and broke the first lookup on a through-a-buffer value).
    PREFIX + "TaintBridge$BySourceThenWindow.class",
    PREFIX + "TaintBridge$WidestFirst.class",
    PREFIX + "TaintBridge$ByWindow.class",
    PREFIX + "TaintBridge$SinkObserver.class",
    // Propagation-event observers are a plugin-facing slot the bridge's own advice calls
    // (firePropagation takes an OpKind), so the observer interface and its closed vocabulary are
    // resolved from the bootstrap loader at the same moment the bridge's inlined advice runs.
    PREFIX + "TaintBridge$PropagationObserver.class",
    PREFIX + "TaintBridge$OpKind.class",
    // The propagation-event seam: the observer interface and the op vocabulary are in the bridge's
    // constant pool (firePropagation references both), so a woven advice path that resolves them
    // through the bootstrap loader must find them beside the bridge.
    PREFIX + "TaintBridge$PropagationObserver.class",
    PREFIX + "TaintBridge$OpKind.class",
    // The pluggable store SPI and the bridge's own default backend: the default backend is an
    // anonymous class of the bridge, created in its static init, so both must be resolvable there.
    PREFIX + "TaintBridge$TaintStore.class",
    // The DEFAULT_STORE anonymous implementation (TaintBridge$1): the bridge's static init
    // creates it, so it is in the same bootstrap moment as EmptyScopeStack.
    PREFIX + "TaintBridge$1.class",
    // The cap notice's ThreadLocal (TaintBridge$2): created in the bridge's static init.
    PREFIX + "TaintBridge$2.class",
    PREFIX + "TaintBridge$WrappedRunnable.class",
    PREFIX + "TaintBridge$WrappedCallable.class",
    PREFIX + "TaintPropagation.class",
    PREFIX + "TaintConcat.class",
    // RASP: a refused sink throws this from a woven call, and the woven call sits in a JDK class
    // that must be able to resolve the exception type.
    PREFIX + "TaintBlockedException.class"
  };

  /**
   * The resource paths to append, copied so a caller cannot mutate the canonical list.
   *
   * @return a fresh array of the bootstrap bridge resource paths
   * @since 1.0.0
   */
  public static String[] resources() {
    return RESOURCES.clone();
  }

  /**
   * The same set as fully qualified class names, for diagnostics and tests.
   *
   * @return every bridge class name, without a trailing {@code .class} and with dots
   * @since 1.0.0
   */
  public static List<String> classNames() {
    List<String> names = new ArrayList<String>(RESOURCES.length);
    for (String resource : RESOURCES) {
      names.add(resource.substring(0, resource.length() - ".class".length()).replace('/', '.'));
    }
    return names;
  }
}
