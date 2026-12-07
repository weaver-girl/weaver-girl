package com.github.cc11001100.weavergirl.api.taint;

/**
 * Thrown by a since-a-refused sink when the RASP policy chooses to fail the call loudly.
 *
 * <p>A refused call has two legitimate outcomes: answer the method type's zero value and let the
 * request continue on empty data, or throw and let the application's own error path render a
 * {@code 403}/{@code 500}. The zero value is right for a sink whose failure is harmless (a lookup
 * that returns nothing); throwing is right for one whose "success" with empty data is dangerous
 * (a write, an authorisation decision). The policy decides which, per sink, by returning
 * {@link #throwOnHit()} from {@link Taint#setSinkRejection}.
 *
 * <p>The exception carries the sink kind and the values, so the application (or an exporter) can
 * name the rule that stopped it without parsing a message.
 *
 * @since 1.0.0
 */
public class TaintBlockedException extends SecurityException {

  private static final long serialVersionUID = 1L;

  private final String sinkKind;

  /**
   * Creates the exception.
   *
   * @param sinkKind the sink family the policy refused
   */
  public TaintBlockedException(String sinkKind) {
    super("blocked by taint policy: " + sinkKind);
    this.sinkKind = sinkKind;
  }

  /**
   * The sink family the policy refused.
   *
   * @return the sink kind
   */
  public String sinkKind() {
    return sinkKind;
  }
}
