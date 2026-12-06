package com.github.cc11001100.weavergirl.core.transformer;

import com.github.cc11001100.weavergirl.api.probe.InstructionProbe;

/**
 * The static hook landing point for every {@link InstructionProbe} event.
 *
 * <p>The weavers emit one {@code invokestatic} per event into the application's class. That call
 * lands on one of the typed entry points below, which boxes the event's values into the probe
 * protocol and fans out to the registered probes. Each entry point's signature matches exactly the
 * descriptor its weaver emits — a mismatched descriptor is a {@code NoSuchMethodError} at the first
 * woven call.
 *
 * <p>Class and method are not passed by the weaver: pushing them would need extra stack shuffling
 * in every weaver, and the weaver is already the trusted layer that decided <em>which</em> method it
 * entered. A consumer that needs the location reads it from the probe's own context (a matcher in
 * {@link InstructionProbe#wants}) or from the call stack. Event values are what only the instruction
 * knows, and those are passed.
 *
 * <p>Public because the woven code resolves it from the application's class loader.
 *
 * @since 1.0.0
 */
public final class InstructionProbeHooks {

  private InstructionProbeHooks() {}

  /** The registered probes; replaced wholesale, never mutated in place. */
  private static volatile InstructionProbe[] probes = new InstructionProbe[0];

  /**
   * Replaces the registered probes.
   *
   * @param next the probes to dispatch to, or null for none
   */
  public static void setProbes(InstructionProbe[] next) {
    probes = next == null ? new InstructionProbe[0] : next.clone();
  }

  /**
   * The probes currently registered.
   *
   * @return a snapshot, never null
   */
  public static InstructionProbe[] probes() {
    return probes;
  }

  // --- arithmetic: (className, methodName, opcode, result) from ArithmeticWeaver ---

  /** An arithmetic result. */
  public static void arithmetic(
      String className, String methodName, int opcode, Object result) {
    dispatch(InstructionProbe.Event.ARITHMETIC, className, methodName, opcode, result, null);
  }

  // --- conversion: (className, methodName, opcode, source, converted) ---

  /** A numeric conversion with both sides. */
  public static void conversion(
      String className, String methodName, int opcode, Object source, Object converted) {
    dispatch(InstructionProbe.Event.CONVERSION, className, methodName, opcode, source, converted);
  }

  // --- branch: (methodName, site, opcode, taken) ---

  /** A conditional jump's outcome. */
  public static void branch(String methodName, int site, int opcode, int taken) {
    dispatch(InstructionProbe.Event.BRANCH, null, methodName, site, opcode, Integer.valueOf(taken));
  }

  // --- switch key: (methodName, site, key) ---

  /** A switch dispatch key. */
  public static void switchKey(String methodName, int site, int key) {
    dispatch(InstructionProbe.Event.SWITCH, null, methodName, site, Integer.valueOf(key), null);
  }

  // --- switch arm: (methodName, site, arm) ---

  /** The arm a switch took (-1 = default). */
  public static void switchArm(String methodName, int site, int arm) {
    dispatch(InstructionProbe.Event.SWITCH, null, methodName, site, null, Integer.valueOf(arm));
  }

  // --- allocation: (Object array, String type, int length) from AllocationWeaver ---

  /** An allocation: the object (or null), its type internal name, and the array length. */
  public static void allocation(Object object, String type, int length) {
    dispatch(InstructionProbe.Event.ALLOCATION, null, null, length, object, type);
  }

  // --- constructed: (String type, Object instance) ---

  /** The identity of a {@code new} object after its {@code <init>} returned. */
  public static void constructed(String type, Object instance) {
    dispatch(InstructionProbe.Event.ALLOCATION, null, null, 0, instance, type);
  }

  // --- array length: (Object array, int length) from ArrayAccessWeaver ---

  /** An {@code arraylength}. */
  public static void arrayLength(Object array, int length) {
    dispatch(InstructionProbe.Event.ARRAY_ACCESS, null, null, length, array, null);
  }

  // --- array load: (Object array, int index, Object element) ---

  /** An element read. */
  public static void arrayLoad(Object array, int index, Object element) {
    dispatch(InstructionProbe.Event.ARRAY_ACCESS, null, null, index, array, element);
  }

  // --- array store: (Object array, int index, Object element) ---

  /** An element write. */
  public static void arrayStore(Object array, int index, Object element) {
    dispatch(InstructionProbe.Event.ARRAY_ACCESS, null, null, index, array, element);
  }

  // --- monitor: (Object monitor) before, () after ---

  /** A monitor entry. */
  public static void monitorEnter(Object monitor) {
    dispatch(InstructionProbe.Event.MONITOR, null, null, 1, monitor, null);
  }

  /** A monitor exit (the object was consumed by the instruction). */
  public static void monitorExit() {
    dispatch(InstructionProbe.Event.MONITOR, null, null, 0, null, null);
  }

  // --- constant: (String owner, String method, String descriptor, String literal) -> String ---

  /**
   * A string constant. The probe cannot replace it — only report — so the same literal is returned
   * unchanged, keeping the weaver's replacement contract total.
   */
  public static String constant(
      String owner, String method, String descriptor, String literal) {
    dispatch(InstructionProbe.Event.CONSTANT, null, method, 0, literal, descriptor);
    return literal;
  }

  // --- local: (String method, int slot, int opcode, Object value) ---

  /** A local-variable read, write or increment. */
  public static void local(String method, int slot, int opcode, Object value) {
    dispatch(InstructionProbe.Event.LOCAL, null, method, opcode, Integer.valueOf(slot), value);
  }

  // --- catch: (Object throwable, String catchType) ---

  /** A caught exception entering a handler. */
  public static void caught(Object throwable, String type) {
    dispatch(InstructionProbe.Event.CATCH, null, null, 0, throwable, type);
  }

  // --- throw: (Throwable throwable, int line) from ThrowWeaver ---

  /** An {@code athrow}. */
  public static void thrown(Throwable throwable, int line) {
    dispatch(InstructionProbe.Event.THROW, null, null, line, throwable, null);
  }

  // --- invokedynamic: (String bootstrapOwner, String bootstrapName, String name, String desc) ---

  /** An {@code invokedynamic} site's linkage identity. */
  public static void indy(
      String bootstrapOwner, String bootstrapName, String name, String descriptor) {
    dispatch(
        InstructionProbe.Event.INVOKEDYNAMIC, null, null, 0, bootstrapOwner + "#" + bootstrapName,
        name + descriptor);
  }

  /** Dispatches one event to every probe that asked for it. */
  private static void dispatch(
      InstructionProbe.Event family,
      String className,
      String methodName,
      int opcode,
      Object first,
      Object second) {
    InstructionProbe[] current = probes;
    if (current.length == 0) {
      return;
    }
    for (int i = 0; i < current.length; i++) {
      InstructionProbe probe = current[i];
      if (!wants(probe, family)) {
        continue;
      }
      try {
        probe.onEvent(family, className, methodName, opcode, first, second);
      } catch (Throwable ignored) {
        // A probe must not break the application. This mirrors the interceptor dispatch, which also
        // isolates a faulty callback instead of letting it change program behaviour.
      }
    }
  }

  private static boolean wants(InstructionProbe probe, InstructionProbe.Event family) {
    InstructionProbe.Event[] events = probe.events();
    if (events == null) {
      return false;
    }
    for (InstructionProbe.Event event : events) {
      if (event == family) {
        return true;
      }
    }
    return false;
  }
}
