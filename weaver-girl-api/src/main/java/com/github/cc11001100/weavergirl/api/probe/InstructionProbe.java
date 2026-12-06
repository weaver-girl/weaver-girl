package com.github.cc11001100.weavergirl.api.probe;

/**
 * Sees the instruction-level events a method/advice hook cannot express.
 *
 * <p>The interceptor registry covers methods, constructors, fields, catch blocks, static
 * initializers and introductions. The events here are the ones that live inside a single
 * instruction and never leave the operand stack: a branch's taken/not-taken outcome, a switch's
 * arm, an arithmetic result, a numeric conversion, an allocation, an array access, a monitor
 * entry/exit, a string/class/numeric constant, a local-variable read/write, a {@code
 * try}/{@code catch} handler entry, an {@code athrow}, and an {@code invokedynamic} site.
 *
 * <p>An implementation is registered through {@code
 * PluginContext#registerInstructionProbe(InstructionProbe)} (or {@code
 * AbstractPlugin#registerInstructionProbe}) and is called with one argument per event, the
 * instruction's values boxed: primitives as their wrapper type, references unchanged.
 *
 * <p><b>Cost.</b> A probe is woven into every selected method as one {@code invokestatic} per event.
 * A wildcard class matcher on a hot application therefore pays for every event of every method; a
 * probe should select the classes it needs and answer {@code false} from {@link #wants} for
 * everything else.
 *
 * <p><b>Threading.</b> Probe methods run on the application's threads, synchronously, inside the
 * woven method. They must be fast and must not throw: a probe that throws is skipped, exactly as a
 * faulty interceptor callback is, so a probe can never change the application's behaviour.
 *
 * <p><b>Reach (1.0.0).</b> Every declared family is wired: arithmetic, conversion, branch, switch,
 * allocation (including the constructed instance), array access, monitor, constant, local, catch,
 * throw and invokedynamic. {@code MONITOR} covers {@code synchronized} <em>blocks</em>; a
 * {@code synchronized} <em>method</em> has no monitor instruction and needs the structural
 * {@code MonitorWeaver} flag rewrite, which is a definition-path-only shape change.
 *
 * @since 1.0.0
 */
public interface InstructionProbe {

  /**
   * The instruction families a probe can receive.
   *
   * @since 1.0.0
   */
  enum Event {
    /** A conditional jump: its site, the opcode, and whether it was taken (1) or not (0). */
    BRANCH,
    /** A switch: its site, the dispatch key, and the arm that ran (-1 = default). */
    SWITCH,
    /** An arithmetic instruction: the opcode and the result it produced. */
    ARITHMETIC,
    /** A numeric conversion: the opcode, the source value, and the converted value. */
    CONVERSION,
    /** An allocation: the object (may be null for a {@code new}), its type, and the array length. */
    ALLOCATION,
    /** An array access: the array, the index and the element ({@code null} before a store). */
    ARRAY_ACCESS,
    /** A monitor: {@code enter=true} for {@code monitorenter}, false for {@code monitorexit}. */
    MONITOR,
    /** A constant: its kind (H/T/S/N) and the value. */
    CONSTANT,
    /** A local variable: its slot, the opcode, and the value read or written. */
    LOCAL,
    /** A caught exception entering a handler, with the handler's catch type. */
    CATCH,
    /** An {@code athrow}, with the throwable. */
    THROW,
    /** An {@code invokedynamic} site: its bootstrap and the site's dynamic arguments. */
    INVOKEDYNAMIC
  }

  /**
   * Whether this probe wants a class's events. Called once per class per transform.
   *
   * @param className the class's dotted name
   * @return true to weave this class
   */
  boolean wants(String className);

  /**
   * The event families this probe handles. Returning a narrow set is what keeps a probe cheap:
   * only those weavers are woven into a selected class.
   *
   * @return the events to receive
   */
  Event[] events();

  /**
   * Called for each selected event.
   *
   * <p>{@code className} and {@code methodName} are populated for the families whose weaver already
   * carries them (arithmetic, conversion, branch, local, constant); for the value-only families they
   * are null and the location comes from the {@link #wants} matcher.
   *
   * @param event the event family
   * @param className the class that emitted the event, or null when the weaver does not pass it
   * @param methodName the method that emitted the event, or null for a value-only family
   * @param opcode the JVM opcode (a branch/switch site index, a line number, or a slot index)
   * @param first the first value (a branch's taken flag, a key, a source, an object, a throwable)
   * @param second the second value (a converted value, an element, a catch type, a descriptor)
   */
  void onEvent(
      Event event, String className, String methodName, int opcode, Object first, Object second);
}
