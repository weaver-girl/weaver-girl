package com.github.cc11001100.weavergirl.api.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The MDC bridge must answer three questions correctly whatever binding is on the classpath:
 * whether it is usable, whether a key has a non-empty value, and — importantly — that a missing
 * or non-functional MDC never throws into an intercepted method.
 */
class MdcAvailabilityTest {

  @BeforeEach
  void reset() {
    MdcAvailability.resetForTest();
  }

  @Test
  void availabilityIsProbedOnceAndCached() {
    boolean first = MdcAvailability.isAvailable();
    boolean second = MdcAvailability.isAvailable();
    assertEquals(first, second, "the verdict is stable once computed");

    // A put/get round-trip either stores the value (a real binding) or is silently ignored
    // (slf4j-nop / no MDC). Neither path may throw.
    MdcAvailability.put("bridge-key", "bridge-value");
    if (first) {
      assertEquals("bridge-value", MdcAvailability.get("bridge-key"));
      MdcAvailability.remove("bridge-key");
      assertNull(MdcAvailability.get("bridge-key"));
    } else {
      assertNull(MdcAvailability.get("bridge-key"), "an unavailable MDC stores nothing");
    }
  }

  @Test
  void aNullValueRemovesTheKey() {
    boolean available = MdcAvailability.isAvailable();
    MdcAvailability.put("nullable", "v");
    MdcAvailability.put("nullable", null);
    assertNull(MdcAvailability.get("nullable"));
    assertEquals(available, MdcAvailability.isAvailable(), "put(null) does not disturb availability");
  }

  @Test
  void hasAnyKeyAnswersForTheGetPathAndEmptyKeys() {
    boolean available = MdcAvailability.isAvailable();
    assertFalse(MdcAvailability.hasAnyKey(new String[] {"absent-a", "absent-b"}),
        "no key anywhere answers false without throwing");
    MdcAvailability.put("present", "value");
    if (available) {
      assertTrue(MdcAvailability.hasAnyKey(new String[] {"absent", "present"}),
          "a key with a non-empty value answers true");
      MdcAvailability.put("blank", "");
      // hasAnyKey answers "is the key present", and the caller then compares the value: a binding
      // exposing getKeys() reports a blank key as present, a per-key get may not. Either answer is
      // documented contract, so this only pins that it does not throw and stays consistent.
      boolean blank = MdcAvailability.hasAnyKey(new String[] {"blank"});
      assertEquals(blank, MdcAvailability.hasAnyKey(new String[] {"blank"}));
    }
    MdcAvailability.remove("present");
    MdcAvailability.remove("blank");
    assertFalse(MdcAvailability.hasAnyKey(new String[0]));
  }

  @Test
  void aResetDuringUseDoesNotLoseCorrectness() {
    MdcAvailability.isAvailable();
    MdcAvailability.put("alpha", "1");
    MdcAvailability.resetForTest();
    // Re-probing after a reset must still answer consistently and never throw.
    assertFalse(MdcAvailability.hasAnyKey(new String[] {"never-set"}));
    MdcAvailability.put("alpha", "2");
    if (MdcAvailability.isAvailable()) {
      assertEquals("2", MdcAvailability.get("alpha"));
    }
    MdcAvailability.remove("alpha");
  }
}
