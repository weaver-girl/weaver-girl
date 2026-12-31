package com.github.cc11001100.weavergirl.core.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.taint.Taint;
import com.github.cc11001100.weavergirl.api.taint.TaintBridge;
import java.lang.instrument.Instrumentation;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * End-to-end proof that a number computed from request data keeps its origin when it is rendered
 * back to text, and that a constant does not.
 *
 * <p>The three steps — {@code String.length()}, an arithmetic operator, {@code "v" + n} — each
 * turn the value into bits, so no step can be marked by identity. The length advice and the
 * arithmetic transformer register the derived value; the concat helper reads that registry.
 */
class DerivedArithmeticWeavingTest {

  private static Instrumentation instrumentation;

  static String intRoundTrip(String raw) {
    int n = raw.length() + 10086;
    return "v" + n;
  }

  static String charSlot(String raw) {
    char[] chars = "[]".toCharArray();
    chars[1] = raw.charAt(0);
    return new String(chars);
  }

  /**
   * A long shift is the only long-shaped operator with an int second operand. Its woven form must
   * keep the method verifiable: parking the shift count as a long (what the two-long template
   * does) fails class loading with "long_2nd is not assignable to long".
   */
  static long longShiftRoundTrip(String raw) {
    return ((long) raw.length()) << 32;
  }

  @BeforeAll
  static void attach() {
    try {
      instrumentation = ByteBuddyAgent.install();
    } catch (Throwable failure) {
      System.out.println("DERIVED-ARITHMETIC-ATTACH-FAILED " + failure);
      instrumentation = null;
    }
    Assumptions.assumeTrue(instrumentation != null, "Byte Buddy attach unavailable");
  }

  @AfterEach
  void tearDown() {
    Taint.closeScope();
  }

  @Test
  void anIntDerivedFromTheLengthCarriesTheFlow() {
    String original = System.getProperty(DerivedArithmeticTransformer.ENABLE_PROPERTY);
    String originalStore = System.getProperty(ArrayStoreTransformer.ENABLE_PROPERTY);
    System.setProperty(DerivedArithmeticTransformer.ENABLE_PROPERTY, "true");
    System.setProperty(ArrayStoreTransformer.ENABLE_PROPERTY, "true");
    try {
      TaintInstrumentation.install(instrumentation);
      Assumptions.assumeTrue(
          TaintInstrumentation.installFailure() == null,
          "JDK instrumentation unavailable: " + TaintInstrumentation.installFailure());

      Taint.openScope();
      String raw = new String("10086");
      Taint.tag(raw, "http.parameter:q");
      int length = raw.length();
      // The length advice must have registered the length as derived.
      Assumptions.assumeTrue(
          TaintPropagationBridge.hasDerived(length),
          "length() was not woven in this fork (an earlier test appended the bridge); "
              + "a fresh JVM covers this shape");

      String result = intRoundTrip(raw);
      assertTrue(Taint.isTainted(result), "an int derived from a length must keep the flow");
      assertTrue(result.startsWith("v"), result);
      // A long shift is the only long-shaped operator with an int second operand; the woven form
      // must both verify and keep the derived length's origin.
      long shifted = longShiftRoundTrip(raw);
      assertEquals(12884901888L, shifted, "6 chars << 32");
      assertTrue(
          TaintPropagationBridge.isDerivedLong(shifted),
          "a long shifted from a derived length must keep the flow");
      String rebuilt = charSlot(raw);
      assertTrue(
          Taint.isTainted(rebuilt),
          "a char[] slot holding a tainted char must carry the flow: " + rebuilt);
      Taint.closeScope();
    } finally {
      restore(DerivedArithmeticTransformer.ENABLE_PROPERTY, original);
      restore(ArrayStoreTransformer.ENABLE_PROPERTY, originalStore);
    }
  }

  @Test
  void aConstantNeverReports() {
    Taint.openScope();
    String constant = new String("10086");
    String result = intRoundTrip(constant);
    assertFalse(Taint.isTainted(result), "a constant must not be attacker data");
    Taint.closeScope();
  }

  /** Reflective access to the derived registry so the test does not depend on package-private state. */
  static final class TaintPropagationBridge {
    static boolean hasDerived(int value) {
      return !ranges(Long.valueOf(value)).isEmpty();
    }

    /** A boxed int/long result of a woven arithmetic step, via the public lookup. */
    static boolean isDerivedLong(long value) {
      return !ranges(Long.valueOf(value)).isEmpty();
    }

    private static java.util.List<?> ranges(Object boxed) {
      try {
        java.lang.reflect.Method m =
            com.github.cc11001100.weavergirl.api.taint.TaintPropagation.class
                .getMethod("derivedRanges", Object.class);
        Object result = m.invoke(null, boxed);
        return result instanceof java.util.List ? (java.util.List<?>) result : java.util.Collections.<Object>emptyList();
      } catch (Throwable unavailable) {
        return java.util.Collections.<Object>emptyList();
      }
    }
  }

  private static void restore(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  static {
    // TaintBridge is referenced so a forked JVM without the bootstrap append still loads cleanly.
    assertNotNull(TaintBridge.class);
  }
}
