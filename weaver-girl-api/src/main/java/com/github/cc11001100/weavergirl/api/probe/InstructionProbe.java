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
 * <p>That model — a method's own instructions plus the call sites and constants inside it — is
 * {@code process} instrumentation: it observes what executes, and it can never deflect one call.
 * A call that must be decided before it runs, or a value that must be handed back changed, is
 * the product layer's job ({@code PluginContext#registerCallSiteSensor} for a sink check,
 * a method hook for an around advice), not a probe's.
 *
 * <p><b>Reach (1.1.0).</b> Every declared {@link #events()} family is wired: arithmetic,
 * conversion, branch, switch, allocation (including the constructed instance), array access,
 * monitor, string constant, local, catch, throw and invokedynamic. {@code MONITOR} covers
 * {@code synchronized} <em>blocks</em>; a {@code synchronized} <em>method</em> has no monitor
 * instruction and needs the structural {@code MonitorWeaver} flag rewrite, which is a
 * definition-path-only shape change. The {@link #reads()} families are the code-structure pass: it
 * runs once per class on the definition path, reports compile-time facts, and inserts nothing into
 * the method body.
 *
 * <p><b>Field access.</b> A direct {@code getfield}/{@code putfield} is reported through
 * {@link Event#FIELD_ACCESS}. It is read-only here; a product that must <em>replace</em> the value
 * uses a field interceptor (which rewrites the store) rather than a probe, so an observer can never
 * silently change what a field receives.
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
    INVOKEDYNAMIC,

    /**
     * A source line the method reaches, once per distinct line: {@code first} is the line number.
     * The class file's {@code LineNumberTable} supplies it, so a class compiled without debug
     * information reports nothing.
     *
     * @since 1.1.0
     */
    LINE,
    /**
     * A loop's back-edge: the method re-enters a block it has already passed. {@code opcode} is a
     * per-method back-edge site index. A method that reports no {@code LOOP} cannot iterate.
     *
     * @since 1.1.0
     */
    LOOP,
    /**
     * An {@code instanceof} or {@code checkcast}: {@code first} is the checked or cast value, and
     * {@code second} the target type's internal name. For {@code instanceof}, {@code opcode} is the
     * result the JVM computed (1 or 0).
     *
     * @since 1.1.0
     */
    TYPE_CHECK,
    /**
     * An {@code ldc} of a {@code Class} or {@code MethodType} constant: {@code second} is that
     * constant's JVM descriptor ({@code Ljava/lang/String;} for a class, {@code ()V} for a method
     * type).
     *
     * @since 1.1.0
     */
    CLASS_CONSTANT,
    /**
     * An {@code iconst}/{@code bipush}/{@code sipush}/{@code ldc} numeric literal: {@code opcode}
     * is the instruction that loaded it and {@code second} the boxed value. The opcode is kept
     * because it says how the literal was encoded ({@code iconst_0} for 0 versus a pooled
     * {@code ldc} for 100000).
     *
     * @since 1.1.0
     */
    NUMERIC_CONSTANT,
    /**
     * An {@code ldc} of a {@code MethodHandle} or {@code ConstantDynamic}: {@code first} is
     * {@code kind|owner#name} for a handle (the tag in {@code opcode}) or the constant's name for a
     * {@code condy}, and {@code second} is the descriptor.
     *
     * @since 1.1.0
     */
    DYNAMIC_CONSTANT,
    /**
     * A call site's arguments, captured at the caller: {@code first} is the callee as
     * {@code owner#name}, {@code second} is the {@code Object[]} of boxed arguments, and
     * {@code opcode} is the invocation's opcode (−1 for an {@code invokedynamic} site). This is
     * the only way a JDK method's arguments are visible without weaving {@code java.*}.
     *
     * @since 1.1.0
     */
    CALL_ARGS,
    /**
     * A call site's return value, captured at the caller: {@code first} is the callee as
     * {@code owner#name}, {@code second} the boxed return value ({@code null} for {@code void}),
     * {@code opcode} the invocation's opcode. With {@code CALL_ARGS} this is a complete data-flow
     * edge through a JDK call.
     *
     * @since 1.1.0
     */
    CALL_RETURN,
    /**
     * A call site that threw out of the callee: {@code first} is the callee as
     * {@code owner#name}, {@code second} the {@code Throwable} it left with, {@code opcode} the
     * invocation's opcode.
     *
     * <p>This is jvm-sandbox's {@code CALL_THROWS}. Without it a call site's failure path was
     * invisible, so a trace could say "this method made that call" but never "and that call
     * failed" — which is exactly what an error-attribution rule needs. The callee itself is
     * usually a JDK or library method that cannot be woven, so the caller is the only place the
     * throwable is reachable.
     *
     * <p>Like the other call-site families this is woven only when a probe also asks for it, and
     * the hook is emitted as a try/catch around the invocation, so a call that returns normally
     * costs one extra frame entry and no callback.
     *
     * @since 1.1.0
     */
    CALL_THROW,

    /**
     * A direct field read or write inside a method body — {@code getfield}/{@code putfield} and
     * their static forms. The field's identity is reported rather than baked into the woven call,
     * so one weave observes several fields and a consumer can tell them apart:
     * {@code first} is {@code owner#name}, {@code second} is the value (the value stored for a
     * write; for a read the value the access yielded), and {@code opcode} is the JVM opcode
     * ({@code GETFIELD}, {@code PUTFIELD}, {@code GETSTATIC}, {@code PUTSTATIC}) so a read and a
     * write are distinguishable. A static field has no receiver and reports {@code target=null}
     * here, exactly as a method hook reports a static method's receiver.
     *
     * <p>Unlike an accessor rewrite (which only sees {@code getX}/{@code setX}), this is the only
     * way a field touched inside an arbitrary method body is visible. The value is reported, not
     * replaced: replacement is the field interceptor's job, which this family observes alongside.
     *
     * @since 1.1.0
     */
    FIELD_ACCESS,

    /**
     * A method call a woven method makes, reported before and after with the callee's identity and
     * the elapsed nanoseconds. This is {@code CallWeaver}'s FULL style — the trace-grade call
     * event: {@code CALL_BEFORE} ({@code first}={@code owner#name}, {@code second}=descriptor,
     * {@code opcode}=invocation opcode), {@code CALL_RETURN} (… plus {@code second}=elapsed nanos),
     * and {@code CALL_THROW} (… plus the throwable). It differs from {@link #CALL_ARGS}/{@link
     * #CALL_RETURN}/{@link #CALL_THROW} in carrying the per-call elapsed time, which is what a
     * slow-call attribution and an RPC/DB span need; the argument-capture families give values but
     * no timing.
     *
     * <p>To keep the two call-site families apart, this family reports only its own events (before/
     * after/throw with timing), never the {@code CALL_ARGS}/value events; the hook landing point
     * tags them so {@link #onEvent} can tell which side a report came from (see the
     * {@code dispatch} contract below).
     *
     * <p><b>Selection.</b> Like the other call-site families this is reported per callee; the plan
     * matches any callee, so its cost is bounded by the probe's {@code wants} matcher and its
     * {@link #calleeNarrowing}.
     *
     * @since 1.2.0
     */
    CALL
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
   * The callees whose call sites this probe cares about, for {@link Event#CALL_ARGS},
   * {@link Event#CALL_RETURN} and {@link Event#CALL_THROW}.
   *
   * <p>The call-site families cannot be narrowed by a method plan: a call to any callee can appear
   * in any method. Without this, a probe that wants the arguments of one JDK call forces the
   * caller of every call in the class to be wrapped — a large cost on a hot application. Returning
   * one or more selectors here bounds the weave to those callees. The default, {@code null}, keeps
   * the historical "every call site" behaviour, so an existing probe is unchanged.
   *
   * <p>This is a hint, not a qualification: the probe's {@link #wants} still decides the classes,
   * and (like every family) the hook fires only for the callees that match here.
   *
   * @return the callees to narrow to, or null for any callee
   * @since 1.1.0
   */
  default Callee[] calleeNarrowing() {
    return null;
  }

  /**
   * The fields whose accesses this probe cares about, for {@link Event#FIELD_ACCESS}.
   *
   * <p>A field family with no narrowing observes every {@code getfield}/{@code putfield} in the
   * class. Returning selectors here bounds the weave to those fields; an empty array observes
   * nothing (use {@code null} for "any field", the default).
   *
   * @return the fields to narrow to, or null for any field
   * @since 1.1.0
   */
  default FieldSelector[] fieldNarrowing() {
    return null;
  }

  /**
   * One callee a call-site family narrows to.
   *
   * @since 1.1.0
   */
  final class Callee {
    private final String owner;
    private final String name;
    private final String descriptor;

    /**
     * Creates a callee selector.
     *
     * @param owner the callee's dotted owner, for example {@code "java.lang.Runtime"}; null for any
     * @param name the callee's method name; null for any (but never matches a constructor)
     * @param descriptor the callee's JVM descriptor, or null for any overload
     */
    public Callee(String owner, String name, String descriptor) {
      this.owner = owner;
      this.name = name;
      this.descriptor = descriptor;
    }

    /**
     * The callee's dotted owner, or null for any.
     *
     * @return the owner
     */
    public String owner() {
      return owner;
    }

    /**
     * The callee's method name, or null for any.
     *
     * @return the name
     */
    public String name() {
      return name;
    }

    /**
     * The callee's JVM descriptor, or null for any overload.
     *
     * @return the descriptor
     */
    public String descriptor() {
      return descriptor;
    }
  }

  /**
   * One field a {@link Event#FIELD_ACCESS} family narrows to.
   *
   * @since 1.1.0
   */
  final class FieldSelector {
    private final String owner;
    private final String name;

    /**
     * Creates a field selector.
     *
     * @param owner the declaring class's dotted name, or null for any declaring class
     * @param name the field's name, or null for any field
     */
    public FieldSelector(String owner, String name) {
      this.owner = owner;
      this.name = name;
    }

    /**
     * The declaring class's dotted name, or null for any.
     *
     * @return the owner
     */
    public String owner() {
      return owner;
    }

    /**
     * The field's name, or null for any.
     *
     * @return the name
     */
    public String name() {
      return name;
    }
  }

  /**
   * Called for each selected event.
   *
   * <p>{@code methodName} is populated for the families whose weaver carries it: arithmetic,
   * conversion, branch, local, constant, line, loop, class constant, numeric constant, dynamic
   * constant. It is null for the value-only families (allocation, array access, monitor, catch,
   * throw, type check, call arguments, call return). {@code className} is always null — a woven
   * instruction never carries it; use the {@link #wants} matcher for the class.
   *
   * @param event the event family
   * @param className always null; the class is known from {@code wants}
   * @param methodName the method that emitted the event, or null for a value-only family
   * @param opcode the JVM opcode (a branch/switch site index, a line number, a slot index, or an
   *     {@code instanceof} result)
   * @param first the first value (a branch's taken flag, a key, a source, an object, a throwable,
   *     a line number, a callee as {@code owner#name}, a boxed argument array)
   * @param second the second value (a converted value, an element, a catch type, a descriptor, a
   *     target type, a boxed return value)
   */
  void onEvent(
      Event event, String className, String methodName, int opcode, Object first, Object second);
}
