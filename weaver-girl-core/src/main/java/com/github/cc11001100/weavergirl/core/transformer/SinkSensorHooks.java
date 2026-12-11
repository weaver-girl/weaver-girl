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

  /** Guards the two registration lists together with their dispatch arrays; never the lists. */
  private static final Object LOCK = new Object();

  /**
   * The registered sink sensors, each tagged with the owner that registered it.
   *
   * <p>The set is process-wide but registration is per plugin. Keeping the owner lets one plugin
   * withdraw its own sensors without dropping every other plugin's — replacing the whole array
   * would let a second plugin's registration, or any plugin's unload, silently remove the rest.
   */
  private static final java.util.concurrent.CopyOnWriteArrayList<Registration> SENSOR_REGISTRATIONS =
      new java.util.concurrent.CopyOnWriteArrayList<>();

  private static final java.util.concurrent.CopyOnWriteArrayList<Registration>
      CALL_SITE_REGISTRATIONS = new java.util.concurrent.CopyOnWriteArrayList<>();

  /** The dispatch arrays, rebuilt from the registration lists. */
  private static volatile SinkSensor[] sensors = new SinkSensor[0];

  private static volatile CallSiteSensor[] callSiteSensors = new CallSiteSensor[0];

  /** One registered sensor and the owner that registered it. */
  private static final class Registration {
    final Object owner;
    final Object sensor;

    Registration(Object owner, Object sensor) {
      this.owner = owner;
      this.sensor = sensor;
    }
  }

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
   * <p>The standalone form: it overwrites every owner's entries, so it is for a host that owns the
   * whole set (an embedder, or a test). A plugin should use {@link #register} / {@link #unregister}
   * so that another plugin's sensors survive.
   *
   * @param next the sensors, or null for none
   */
  public static void setSensors(SinkSensor[] next) {
    SENSOR_REGISTRATIONS.clear();
    if (next != null) {
      for (int i = 0; i < next.length; i++) {
        if (next[i] != null) {
          SENSOR_REGISTRATIONS.add(new Registration(null, next[i]));
        }
      }
    }
    rebuildSensors();
  }

  /**
   * Registers (or replaces) a sink sensor on behalf of {@code owner}.
   *
   * @param owner the registrant (a plugin's context), or null for a standalone host
   * @param sensor the sensor to register, or null for nothing
   */
  public static void register(Object owner, SinkSensor sensor) {
    if (sensor == null) {
      return;
    }
    synchronized (LOCK) {
      for (Registration registration : SENSOR_REGISTRATIONS) {
        if (registration.owner == owner && registration.sensor == sensor) {
          return;
        }
      }
      SENSOR_REGISTRATIONS.add(new Registration(owner, sensor));
      rebuildSensors();
    }
  }

  /**
   * Withdraws one sink sensor {@code owner} registered.
   *
   * @param owner the owner that registered it, or null for a standalone host
   * @param sensor the sensor instance to withdraw
   */
  public static void unregister(Object owner, SinkSensor sensor) {
    removeEntry(SENSOR_REGISTRATIONS, owner, sensor, true);
  }

  /**
   * Withdraws every sink sensor {@code owner} registered, leaving other owners' entries intact.
   *
   * @param owner the owner whose entries to remove
   */
  public static void unregisterAllSensors(Object owner) {
    removeOwnerEntries(SENSOR_REGISTRATIONS, owner, true);
  }

  private static void removeEntry(
      java.util.List<Registration> registrations, Object owner, Object sensor, boolean sinks) {
    if (sensor == null) {
      return;
    }
    synchronized (LOCK) {
      boolean removed = false;
      for (Registration registration : registrations) {
        if (registration.owner == owner && registration.sensor == sensor) {
          removed = registrations.remove(registration) || removed;
        }
      }
      if (removed) {
        if (sinks) {
          rebuildSensors();
        } else {
          rebuildCallSites();
        }
      }
    }
  }

  private static void removeOwnerEntries(
      java.util.List<Registration> registrations, Object owner, boolean sinks) {
    synchronized (LOCK) {
      boolean removed = false;
      for (Registration registration : registrations) {
        if (registration.owner == owner) {
          removed = registrations.remove(registration) || removed;
        }
      }
      if (removed) {
        if (sinks) {
          rebuildSensors();
        } else {
          rebuildCallSites();
        }
      }
    }
  }

  /** Recomputes the sink-sensor array and bumps the revision. */
  private static void rebuildSensors() {
    java.util.List<SinkSensor> live = new java.util.ArrayList<>(SENSOR_REGISTRATIONS.size());
    for (Registration registration : SENSOR_REGISTRATIONS) {
      live.add((SinkSensor) registration.sensor);
    }
    sensors = live.toArray(new SinkSensor[0]);
    revision.incrementAndGet();
  }

  /** Recomputes the call-site-sensor array and bumps the revision. */
  private static void rebuildCallSites() {
    java.util.List<CallSiteSensor> live =
        new java.util.ArrayList<>(CALL_SITE_REGISTRATIONS.size());
    for (Registration registration : CALL_SITE_REGISTRATIONS) {
      live.add((CallSiteSensor) registration.sensor);
    }
    callSiteSensors = live.toArray(new CallSiteSensor[0]);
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
   * <p>The standalone form, for a host that owns the whole set; see {@link #setSensors}.
   *
   * @param next the sensors, or null for none
   */
  public static void setCallSiteSensors(CallSiteSensor[] next) {
    CALL_SITE_REGISTRATIONS.clear();
    if (next != null) {
      for (int i = 0; i < next.length; i++) {
        if (next[i] != null) {
          CALL_SITE_REGISTRATIONS.add(new Registration(null, next[i]));
        }
      }
    }
    rebuildCallSites();
  }

  /**
   * Registers (or replaces) a call-site sensor on behalf of {@code owner}.
   *
   * @param owner the registrant (a plugin's context), or null for a standalone host
   * @param sensor the sensor to register, or null for nothing
   */
  public static void registerCallSite(Object owner, CallSiteSensor sensor) {
    if (sensor == null) {
      return;
    }
    synchronized (LOCK) {
      for (Registration registration : CALL_SITE_REGISTRATIONS) {
        if (registration.owner == owner && registration.sensor == sensor) {
          return;
        }
      }
      CALL_SITE_REGISTRATIONS.add(new Registration(owner, sensor));
      rebuildCallSites();
    }
  }

  /**
   * Withdraws one call-site sensor {@code owner} registered.
   *
   * @param owner the owner that registered it, or null for a standalone host
   * @param sensor the sensor instance to withdraw
   */
  public static void unregisterCallSite(Object owner, CallSiteSensor sensor) {
    removeEntry(CALL_SITE_REGISTRATIONS, owner, sensor, false);
  }

  /**
   * Withdraws every call-site sensor {@code owner} registered.
   *
   * @param owner the owner whose entries to remove
   */
  public static void unregisterAllCallSites(Object owner) {
    removeOwnerEntries(CALL_SITE_REGISTRATIONS, owner, false);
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
