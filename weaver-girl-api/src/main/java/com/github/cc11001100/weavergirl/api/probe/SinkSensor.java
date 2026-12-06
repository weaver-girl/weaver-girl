package com.github.cc11001100.weavergirl.api.probe;

/**
 * A taint sink check the base weaves into a method's own body.
 *
 * <p>An IAST sink often lives inside a method that never returns to a caller-side hook — a response
 * writer that flushes, a URL that connects, a template that evaluates. A method interceptor can wrap
 * such a method, but the base's own taint sink ({@code Taint.sink}) is the primitive that turns a
 * value into a finding, and it can be called <em>inside</em> the method before the body runs.
 *
 * <p>This is what lets a product declare "check the 2nd argument of
 * {@code javax.servlet.ServletResponse.getWriter}'s caller, or the value a renderer returns" as data,
 * instead of shipping a hand-written {@code ClassFileTransformer}. The base weaves one
 * {@code Taint.sink(kind, value)} call, governed by its lifecycle, class filters and isolation, and
 * the woven call targets only the base's public {@code Taint} — never a product class, which the
 * application loader cannot resolve.
 *
 * <p>Register with {@code PluginContext#registerSinkSensor(SinkSensor)}. The check runs on the
 * application's thread, synchronously; a sensor that throws is skipped.
 *
 * @since 1.0.0
 */
public interface SinkSensor {

  /**
   * Whether this sensor should be woven into a class.
   *
   * <p>The check adds one {@code invokestatic} per selected return, so a sensor should name the
   * classes it needs rather than match everything.
   *
   * @param className the class's dotted name
   * @return true to weave this class
   */
  boolean wants(String className);

  /**
   * The sink annotations this sensor contributes. Each entry is one method to check.
   *
   * @return the sink sites, never null
   */
  java.util.List<SinkSite> sites();

  /**
   * One method's sink check.
   *
   * @since 1.0.0
   */
  final class SinkSite {
    /**
     * A parameter to check on method entry, or the returned value before the method returns.
     */
    public static final class Target {
      private final int argumentIndex;
      private final boolean returnValue;
      private final boolean receiver;

      private Target(int argumentIndex, boolean returnValue, boolean receiver) {
        this.argumentIndex = argumentIndex;
        this.returnValue = returnValue;
        this.receiver = receiver;
      }

      /**
       * Checks the zero-based parameter at {@code index} when the method is entered.
       *
       * @param index the parameter position
       * @return the target
       */
      public static Target argument(int index) {
        if (index < 0) {
          throw new IllegalArgumentException("argument index must be >= 0");
        }
        return new Target(index, false, false);
      }

      /**
       * Checks the value the method returns.
       *
       * @return the target
       */
      public static Target returnValue() {
        return new Target(-1, true, false);
      }

      /**
       * Checks the receiver ({@code this}) when the method is entered.
       *
       * <p>This is the "object itself" position an IAST policy expresses as {@code O}: a sink
       * method that acts on the object's own state (a serializer that writes {@code this}, a
       * entity checker that trusts its fields) can carry a payload without any argument naming it.
       * A static method has no receiver, so this target is skipped for it.
       *
       * @return the target
       * @since 1.0.0
       */
      public static Target receiver() {
        return new Target(-1, false, true);
      }

      /**
       * Whether this target is the receiver.
       *
       * @return true for a receiver check
       */
      public boolean isReceiver() {
        return receiver;
      }

      /**
       * Whether this target is the returned value.
       *
       * @return true for a return-value check
       */
      public boolean isReturnValue() {
        return returnValue;
      }

      /**
       * The parameter index, or {@code -1} for a return-value check.
       *
       * @return the index
       */
      public int argumentIndex() {
        return argumentIndex;
      }
    }

    private final String className;
    private final String methodName;
    private final String sinkKind;
    private final java.util.List<Target> targets;

    /**
     * Creates one method's sink check.
     *
     * @param className the declaring class's dotted name
     * @param methodName the method name
     * @param sinkKind the sink label recorded in the finding
     * @param targets the values to check
     */
    public SinkSite(
        String className, String methodName, String sinkKind, java.util.List<Target> targets) {
      this.className = className;
      this.methodName = methodName;
      this.sinkKind = sinkKind;
      this.targets = targets == null ? java.util.Collections.<Target>emptyList() : targets;
    }

    /**
     * The declaring class's dotted name.
     *
     * @return the class name
     */
    public String className() {
      return className;
    }

    /**
     * The method name. An overload's descriptor is not part of the site: the check is safe on every
     * overload, because a parameter index that does not exist is skipped.
     *
     * @return the method name
     */
    public String methodName() {
      return methodName;
    }

    /**
     * The sink label.
     *
     * @return the sink label
     */
    public String sinkKind() {
      return sinkKind;
    }

    /**
     * The values to check.
     *
     * @return the targets
     */
    public java.util.List<Target> targets() {
      return targets;
    }
  }
}
