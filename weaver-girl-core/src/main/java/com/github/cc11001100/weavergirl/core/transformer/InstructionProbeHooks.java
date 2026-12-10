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
 * <p>The class is not passed by any weaver, and the method only by the families whose weaver
 * already carries it: pushing them would need extra stack shuffling in every weaver, and the
 * weaver is already the trusted layer that decided <em>which</em> class and method it entered. A
 * consumer that needs the exact location reads it from the probe's own context (the matcher in
 * {@link InstructionProbe#wants}) — the probe's {@code className} argument is therefore always
 * null, and a family that reports a method name is listed in {@link InstructionProbe#onEvent}'s
 * contract.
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
   * Bumped on every {@link #setProbes}. The engine compares it with the revision it installed
   * against: a probe registered after the engine started has to make the installed chain look
   * stale, otherwise its weavers are never added and the probe silently receives nothing.
   */
  private static final java.util.concurrent.atomic.AtomicLong REVISION =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * Replaces the registered probes.
   *
   * @param next the probes to dispatch to, or null for none
   */
  public static void setProbes(InstructionProbe[] next) {
    probes = next == null ? new InstructionProbe[0] : next.clone();
    REVISION.incrementAndGet();
  }

  /**
   * The number of probe-set changes since the JVM started.
   *
   * @return a monotonically increasing revision
   */
  public static long revision() {
    return REVISION.get();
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

  // --- The families added in 1.1.0. Their weavers are the ones the engine already shipped
  // (LineWeaver, LoopWeaver, TypeCheckWeaver, ClassConstantWeaver, NumericConstantWeaver,
  // DynamicConstantWeaver, CallArgsWeaver, CallReturnWeaver); before this round a plugin had no
  // way to reach them, so a probe could see a branch but not the line it ran on.

  // --- line: (String method, int line) from LineWeaver ---

  /** A source line reached, with the method it belongs to. */
  public static void line(String method, int line) {
    dispatch(InstructionProbe.Event.LINE, null, method, line, Integer.valueOf(line), null);
  }

  // --- loop: (String method, int site) from LoopWeaver ---

  /** A loop back-edge. */
  public static void loop(String method, int site) {
    dispatch(InstructionProbe.Event.LOOP, null, method, site, Integer.valueOf(site), null);
  }

  // --- type check: (Object value, int result, String type) from TypeCheckWeaver ---

  /** An {@code instanceof}, with its result (1/0) and target type. */
  public static void instanceOf(Object value, int result, String type) {
    dispatch(
        InstructionProbe.Event.TYPE_CHECK, null, null, result, value, type.replace('/', '.'));
  }

  /** A {@code checkcast}, with the value and target type. */
  public static void cast(Object value, String type) {
    dispatch(InstructionProbe.Event.TYPE_CHECK, null, null, -1, value, type.replace('/', '.'));
  }

  // --- class constant: (String method, String typeDescriptor) from ClassConstantWeaver ---

  /** A {@code Class} or {@code MethodType} constant. */
  public static void classConstant(String method, String descriptor) {
    dispatch(InstructionProbe.Event.CLASS_CONSTANT, null, method, 0, descriptor, null);
  }

  // --- numeric constant: (String method, int opcode, Object value) from NumericConstantWeaver ---

  /** A numeric literal, with the opcode that encoded it. */
  public static void numericConstant(String method, int opcode, Object value) {
    dispatch(InstructionProbe.Event.NUMERIC_CONSTANT, null, method, opcode, value, null);
  }

  // --- dynamic constant: (String method, String owner, String name, String desc, int tag) ---

  /** A {@code MethodHandle} constant: the target and its reference-kind tag. */
  public static void methodHandle(
      String method, String owner, String name, String descriptor, int tag) {
    dispatch(
        InstructionProbe.Event.DYNAMIC_CONSTANT,
        null,
        method,
        tag,
        owner.replace('/', '.') + "#" + name,
        descriptor);
  }

  // --- dynamic constant: (method, name, desc, bootstrapOwner, bootstrapName, argCount) ---

  /**
   * A {@code ConstantDynamic}: the constant's name and descriptor, and its bootstrap.
   *
   * <p>The bootstrap argument count arrives as a string from the weaver, so it is parsed back to
   * an int here. A count that does not parse is reported as −1 rather than throwing: this runs
   * inside woven code and a probe must never be able to break the application.
   */
  public static void dynamicConstant(
      String method,
      String name,
      String descriptor,
      String bootstrapOwner,
      String bootstrapName,
      String argumentCount) {
    int count;
    try {
      count = Integer.parseInt(argumentCount);
    } catch (RuntimeException unparsable) {
      count = -1;
    }
    dispatch(
        InstructionProbe.Event.DYNAMIC_CONSTANT,
        null,
        method,
        count,
        bootstrapOwner.replace('/', '.') + "#" + bootstrapName,
        name + descriptor);
  }

  // --- call arguments: (String owner, String name, String desc, Object[] args) ---

  /** A call site's arguments, at the caller. */
  public static void callArgs(String owner, String name, String descriptor, Object[] arguments) {
    dispatch(
        InstructionProbe.Event.CALL_ARGS,
        null,
        null,
        0,
        owner.replace('/', '.') + "#" + name,
        arguments == null ? EMPTY_ARGUMENTS : arguments);
  }

  // --- call return: (String owner, String name, String desc, Object value) ---

  /** A call site's return value, at the caller. */
  public static void callReturn(String owner, String name, String descriptor, Object value) {
    dispatch(
        InstructionProbe.Event.CALL_RETURN,
        null,
        null,
        0,
        owner.replace('/', '.') + "#" + name,
        value);
  }

  /**
   * The return landing point a throw-only plan needs.
   *
   * <p>{@code CallReturnWeaver} emits its return hook unconditionally; a plan that only wants the
   * throw path still has to point that hook somewhere, and somewhere that reports nothing. This
   * is the descriptor of {@link #callReturn} with no dispatch.
   */
  public static void callReturnIgnored(
      String owner, String name, String descriptor, Object value) {
    // Deliberately empty: the plan asked for the throw path, not the return value.
  }

  /** A call site that threw out of the callee, at the caller. */
  public static void callThrow(
      String owner, String name, String descriptor, Throwable thrown) {
    dispatch(
        InstructionProbe.Event.CALL_THROW,
        null,
        null,
        0,
        owner.replace('/', '.') + "#" + name,
        thrown);
  }

  /** The shared empty argument array a {@code callArgs} dispatch uses for a no-argument call. */
  private static final Object[] EMPTY_ARGUMENTS = new Object[0];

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
