package com.github.cc11001100.weavergirl.api.probe;

/**
 * A sink check at a <em>call site</em>: the arguments the application passes to a method it does
 * not own.
 *
 * <p>{@link SinkSensor} checks a method the base can weave. But the method a product cares about
 * may live in {@code java.*} ({@code Runtime.exec}, {@code Statement.execute}, {@code URL.open})
 * and can never be woven, or in a library the product does not edit. The arguments are still on the
 * caller's operand stack before the {@code invoke}, and the base's instruction pass can hand them
 * to {@code Taint.sink} without touching the callee's class.
 *
 * <p>Register with {@code PluginContext#registerCallSiteSensor(CallSiteSensor)}. Each declaration is
 * one callee plus a subset of its argument positions; the base weaves the check at every matching
 * call site.
 *
 * @since 1.0.0
 */
public interface CallSiteSensor {

  /**
   * The callee declarations this sensor contributes.
   *
   * @return the declarations, never null
   */
  java.util.List<CallSite> sites();

  /**
   * One callee's call-site check.
   *
   * @since 1.0.0
   */
  final class CallSite {
    private final String calleeOwner;
    private final String calleeName;
    private final String calleeDescriptor;
    private final String sinkKind;
    private final int[] argumentIndexes;
    private final boolean returnValue;
    private final boolean blockOnHit;

    /**
     * Creates one call-site check.
     *
     * @param calleeOwner the callee's dotted owner, for example {@code "java.lang.Runtime"}
     * @param calleeName the callee's method name, for example {@code "exec"}
     * @param calleeDescriptor the callee's JVM descriptor, or null to match any overload
     * @param sinkKind the sink label recorded in the finding
     * @param argumentIndexes the zero-based formal-parameter positions to check, or null for all
     */
    public CallSite(
        String calleeOwner,
        String calleeName,
        String calleeDescriptor,
        String sinkKind,
        int[] argumentIndexes) {
      this(
          calleeOwner, calleeName, calleeDescriptor, sinkKind, argumentIndexes, false, false);
    }

    /**
     * Creates one call-site check, optionally checking the call's return value.
     *
     * @param calleeOwner the callee's dotted owner
     * @param calleeName the callee's method name
     * @param calleeDescriptor the callee's JVM descriptor, or null to match any overload
     * @param sinkKind the sink label recorded in the finding
     * @param argumentIndexes the parameter positions to check, or null for none
     * @param returnValue true to check the value the call returned
     */
    public CallSite(
        String calleeOwner,
        String calleeName,
        String calleeDescriptor,
        String sinkKind,
        int[] argumentIndexes,
        boolean returnValue) {
      this(
          calleeOwner, calleeName, calleeDescriptor, sinkKind, argumentIndexes, returnValue, false);
    }

    /**
     * Creates one call-site check that can refuse the call (RASP).
     *
     * <p>A refused call never runs the callee: the check happens before the {@code invoke}, and on
     * a hit the site answers the callee's return type's zero value ({@code void} continues). The
     * finding is emitted first, so a blocked call is reported.
     *
     * @param calleeOwner the callee's dotted owner
     * @param calleeName the callee's method name
     * @param calleeDescriptor the callee's JVM descriptor, or null to match any overload
     * @param sinkKind the sink label recorded in the finding
     * @param argumentIndexes the parameter positions to check, or null for none
     * @param returnValue true to check the value the call returned
     * @param blockOnHit true to refuse the call when a checked argument is tainted
     * @since 1.0.0
     */
    public CallSite(
        String calleeOwner,
        String calleeName,
        String calleeDescriptor,
        String sinkKind,
        int[] argumentIndexes,
        boolean returnValue,
        boolean blockOnHit) {
      this.calleeOwner = calleeOwner;
      this.calleeName = calleeName;
      this.calleeDescriptor = calleeDescriptor;
      this.sinkKind = sinkKind;
      this.argumentIndexes = argumentIndexes == null ? null : argumentIndexes.clone();
      this.returnValue = returnValue;
      this.blockOnHit = blockOnHit;
    }

    /**
     * Whether a hit refuses the call.
     *
     * @return true for a RASP call-site rule
     * @since 1.0.0
     */
    public boolean blocksOnHit() {
      return blockOnHit;
    }

    /**
     * Whether the call's return value is checked.
     *
     * @return true for a return-value check
     */
    public boolean checksReturnValue() {
      return returnValue;
    }

    /**
     * The callee owner, dotted.
     *
     * @return the owner
     */
    public String calleeOwner() {
      return calleeOwner;
    }

    /**
     * The callee name.
     *
     * @return the name
     */
    public String calleeName() {
      return calleeName;
    }

    /**
     * The callee descriptor, or null for any overload.
     *
     * @return the descriptor
     */
    public String calleeDescriptor() {
      return calleeDescriptor;
    }

    /**
     * The sink label.
     *
     * @return the label
     */
    public String sinkKind() {
      return sinkKind;
    }

    /**
     * The argument positions to check, or null for all of them.
     *
     * @return the positions
     */
    public int[] argumentIndexes() {
      return argumentIndexes == null ? null : argumentIndexes.clone();
    }
  }
}
