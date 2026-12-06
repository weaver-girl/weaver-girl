package com.github.cc11001100.weavergirl.core.transformer;

import com.github.cc11001100.weavergirl.api.probe.InstructionProbe;

/**
 * The static hook landing point for every {@link InstructionProbe} event.
 *
 * <p>The weavers emit one {@code invokestatic} per event into the application's class. That call
 * lands on one of the typed entry points below, which boxes the event's values into the probe
 * protocol and fans out to the registered probes. The entry points are typed rather than generic so
 * the weaver's hook descriptor matches exactly what the weaver emits (a mismatched descriptor is a
 * {@code NoSuchMethodError} at the first woven call).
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

  // --- arithmetic: (className, methodName, opcode, result) ---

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
