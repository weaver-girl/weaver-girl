package com.github.cc11001100.weavergirl.core;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The per-instance store keeps one context per target and forgets it on demand. */
class PerInstanceStoreTest {

  @AfterEach
  void tearDown() {
    PerInstanceStore.clear();
  }

  /** The same target returns the same context, and a different target gets its own. */
  @Test
  void eachTargetKeepsItsOwnContext() {
    Object first = new Object();
    Object second = new Object();

    Object context = PerInstanceStore.getOrCreate(first);

    assertSame(context, PerInstanceStore.getOrCreate(first));
    assertSame(PerInstanceStore.getOrCreate(second), PerInstanceStore.getOrCreate(second));
    org.junit.jupiter.api.Assertions.assertNotSame(context, PerInstanceStore.getOrCreate(second));
  }

  /** A static target has no instance, so it gets no context. */
  @Test
  void aNullTargetHasNoContext() {
    assertNull(PerInstanceStore.getOrCreate(null));
  }

  /** Removing a target drops its context, and removing nothing changes nothing. */
  @Test
  void removingATargetDropsItsContext() {
    Object target = new Object();
    Object context = PerInstanceStore.getOrCreate(target);

    PerInstanceStore.remove(null);
    assertSame(context, PerInstanceStore.getOrCreate(target));

    PerInstanceStore.remove(target);
    org.junit.jupiter.api.Assertions.assertNotSame(context, PerInstanceStore.getOrCreate(target));
  }

  /**
   * The lookup probe is only safe if the stored weak key answers it: ConcurrentHashMap compares the
   * stored key with the passed one, so {@code IdentityWeakKey.equals(probe)} has to see the same
   * referent. This pins the two directions of the equality, which is what the allocation-free
   * lookup depends on.
   */
  @Test
  void theLookupProbeEqualityGoesBothWays() {
    Object target = new Object();
    Object first = PerInstanceStore.getOrCreate(target);
    // A probe is package-private state; going through the public API twice proves the second call
    // (a probe lookup) finds the first call's entry instead of creating a second context.
    assertSame(first, PerInstanceStore.getOrCreate(target));
    // remove() also goes through the probe now, so a removal that finds the entry proves it: the
    // next lookup must build a fresh context rather than return the removed one.
    PerInstanceStore.remove(target);
    org.junit.jupiter.api.Assertions.assertNotSame(first, PerInstanceStore.getOrCreate(target));
  }

  /** Two objects with the same identity hash and a shared equals() are still distinct targets. */
  @Test
  void identityKeysAreNotConflatedByEquals() {
    PerInstanceStore.clear();
    Object a = new SameEquals("x");
    Object b = new SameEquals("x");
    assertSame(PerInstanceStore.getOrCreate(a), PerInstanceStore.getOrCreate(a));
    org.junit.jupiter.api.Assertions.assertNotSame(
        PerInstanceStore.getOrCreate(a), PerInstanceStore.getOrCreate(b));
  }

  private static final class SameEquals {
    private final String value;

    SameEquals(String value) {
      this.value = value;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof SameEquals && value.equals(((SameEquals) o).value);
    }

    @Override
    public int hashCode() {
      return value.hashCode();
    }
  }

  /** Clearing forgets every target at once. */
  @Test
  void clearingForgetsEveryTarget() {
    Object target = new Object();
    Object context = PerInstanceStore.getOrCreate(target);

    PerInstanceStore.clear();

    org.junit.jupiter.api.Assertions.assertNotSame(context, PerInstanceStore.getOrCreate(target));
  }

  /**
   * The store must not keep the target alive. Before the weak-key change a pertarget/perthis hook
   * over request-scoped objects pinned every one of them until the JVM exited; now a collected
   * target's entry is purged on the next write.
   */
  @Test
  void aCollectedTargetIsNotRetained() {
    PerInstanceStore.clear();
    Object target = new Object();
    PerInstanceStore.getOrCreate(target);
    // Retain one probe per iteration so its slot stays. The dead target adds exactly one extra slot
    // until it is collected and purged; size() drains the reference queue on each call.
    java.util.List<Object> probes = new java.util.ArrayList<>();
    target = null;

    int collectedAt = -1;
    for (int i = 0; i < 40; i++) {
      Object probe = new Object();
      probes.add(probe);
      PerInstanceStore.getOrCreate(probe);
      System.gc();
      try {
        Thread.sleep(25);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      int live = PerInstanceStore.size();
      if (live == probes.size()) {
        // Every live probe has a slot and the target no longer does.
        collectedAt = i;
        break;
      }
    }
    assertTrue(collectedAt >= 0, "a collected target must not keep a slot");
  }
}
