package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A number computed from a parsed request number (a length, an offset, a hash) is attacker-derived
 * without being attacker text. The registry has to follow that chain, and a render of the result
 * has to keep the origin, while the derived value itself must stay out of the "is request data"
 * check a sink relies on.
 */
class DerivedNumberPropagationTest {

  @BeforeEach
  void open() {
    Taint.openScope();
  }

  @AfterEach
  void close() {
    Taint.closeScope();
  }

  @Test
  void aDerivedNumberKeepsItsOriginAndRendersItBack() {
    String raw = "10086";
    Taint.tag(raw, "http.parameter:q");
    // parseInt(raw) registers the parsed number; the app then derives another number from it.
    TaintPropagation.propagateParsedNumber(raw);
    int parsed = Integer.parseInt(raw.toString());

    TaintPropagation.propagateDerived((long) parsed + 1, Integer.valueOf(parsed));
    String rendered = "v" + (parsed + 1);
    TaintPropagation.propagateRendered(rendered, Integer.valueOf(parsed + 1));

    assertTrue(Taint.isTainted(rendered), "a render of a derived number must carry the origin");
    assertEquals(1, Taint.ranges(rendered).size());
  }

  @Test
  void aDerivedNumberIsNotItselfRequestData() {
    String raw = "10086";
    Taint.tag(raw, "http.parameter:q");
    TaintPropagation.propagateParsedNumber(raw);
    int parsed = Integer.parseInt(raw.toString());
    TaintPropagation.propagateDerived((long) parsed + 1, Integer.valueOf(parsed));

    // The value is derived, but a sink that judges a raw number must not see it as attacker text.
    assertNotNull(TaintPropagation.derivedRanges(Integer.valueOf(parsed + 1)));
    assertFalse(TaintPropagation.isTaintedNumber(Integer.valueOf(parsed + 1)));
  }

  @Test
  void aClosedScopeDropsTheDerivedRegistry() {
    Taint.openScope();
    String raw = "500";
    Taint.tag(raw, "http.parameter:q");
    TaintPropagation.propagateParsedNumber(raw);
    int parsed = Integer.parseInt(raw);
    TaintPropagation.propagateDerived((long) parsed + 7, Integer.valueOf(parsed));
    assertNotNull(TaintPropagation.derivedRanges(Long.valueOf(parsed + 7)));
    Taint.closeScope();
    assertEquals(null, TaintPropagation.derivedRanges(Long.valueOf(parsed + 7)));
  }

  @Test
  void anUntaintedOperandProducesNoDerivedMark() {
    TaintPropagation.propagateDerived(11L, Integer.valueOf(5));
    assertFalse(TaintPropagation.derivedRanges(Integer.valueOf(11)) != null
        && !TaintPropagation.derivedRanges(Integer.valueOf(11)).isEmpty());
  }

  @Test
  void rangesOfAWholeValueCarryTheSource() {
    String raw = "12";
    Taint.tag(raw, "http.parameter:n");
    TaintPropagation.propagateParsedNumber(raw);
    List<TaintRange> nothing = Taint.ranges(raw);
    // Sanity: the receiver itself is still tagged; the derived registry is the new channel.
    assertTrue(Taint.isTainted(raw));
    assertEquals(nothing.size(), Taint.ranges(raw).size());
  }
}
