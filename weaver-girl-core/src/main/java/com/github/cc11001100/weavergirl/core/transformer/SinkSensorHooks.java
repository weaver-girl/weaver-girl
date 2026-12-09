package com.github.cc11001100.weavergirl.core.transformer;

import com.github.cc11001100.weavergirl.api.probe.CallSiteSensor;
import com.github.cc11001100.weavergirl.api.probe.SinkSensor;

/**
 * Holds the sink sensors a plugin registered, for {@link WeaverTransformer} to turn into weavers.
 *
 * <p>Unlike {@link InstructionProbeHooks}, this class is not a woven landing point: a
 * {@code SinkSensor} produces weaver plans at transform time, and the woven call goes straight to
 * {@code Taint.sink}. So there is no static dispatch here — only the registration set.
 *
 * @since 1.0.0
 */
public final class SinkSensorHooks {

  private SinkSensorHooks() {}

  private static volatile SinkSensor[] sensors = new SinkSensor[0];

  private static volatile CallSiteSensor[] callSiteSensors = new CallSiteSensor[0];

  /**
   * Bumped every time the sensor set changes.
   *
   * <p>A sensor is woven by an instruction-level weaver the engine registers at install time. A
   * sensor registered <em>after</em> the engine installed would otherwise never get its weaver,
   * and an already-loaded class it wants would keep no check. The engine records the revision it
   * last wired and treats a differing revision as "the installed chain is stale" — the same
   * answer a changed interceptor set gives — so the reload path reinstalls and re-weaves.
   */
  private static final java.util.concurrent.atomic.AtomicLong revision =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * The sensor-set revision, a monotonic counter.
   *
   * @return the current revision
   */
  public static long revision() {
    return revision.get();
  }

  /**
   * Replaces the registered sensors.
   *
   * @param next the sensors, or null for none
   */
  public static void setSensors(SinkSensor[] next) {
    sensors = next == null ? new SinkSensor[0] : next.clone();
    revision.incrementAndGet();
  }

  /**
   * The sensors currently registered.
   *
   * @return a snapshot, never null
   */
  public static SinkSensor[] sensors() {
    return sensors;
  }

  /**
   * Replaces the registered call-site sensors.
   *
   * @param next the sensors, or null for none
   */
  public static void setCallSiteSensors(CallSiteSensor[] next) {
    callSiteSensors = next == null ? new CallSiteSensor[0] : next.clone();
    revision.incrementAndGet();
  }

  /**
   * The call-site sensors currently registered.
   *
   * @return a snapshot, never null
   */
  public static CallSiteSensor[] callSiteSensors() {
    return callSiteSensors;
  }
}
