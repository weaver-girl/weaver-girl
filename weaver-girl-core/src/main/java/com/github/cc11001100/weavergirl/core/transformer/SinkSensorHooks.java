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
   * Replaces the registered sensors.
   *
   * @param next the sensors, or null for none
   */
  public static void setSensors(SinkSensor[] next) {
    sensors = next == null ? new SinkSensor[0] : next.clone();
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
