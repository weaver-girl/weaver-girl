package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A restored scope keeps the id of the scope it was captured from. {@code currentScopeId()} must
 * stay unique per activated scope (an exporter de-duplicates on it), while
 * {@code inheritedScopeId()} answers the ORIGINAL request — the question a product asks when a
 * pooled worker carries on work submitted by a request thread.
 */
class InheritedScopeIdTest {

  @AfterEach
  void closeLeftoverScopes() {
    for (int i = 0; i < 8; i++) {
      Taint.closeScope();
    }
  }

  @Test
  void aNormallyOpenedScopeHasNoInheritedId() {
    Taint.openScope();
    assertTrue(Taint.currentScopeId() != 0L, "an open scope has its own id");
    assertEquals(0L, Taint.inheritedScopeId(), "nothing was inherited");
  }

  @Test
  void withNoScopeBothIdsAreZero() {
    assertEquals(0L, Taint.currentScopeId());
    assertEquals(0L, Taint.inheritedScopeId());
  }

  @Test
  void aRestoredScopeInheritsTheCapturingScopeId() {
    Taint.openScope();
    long requestId = Taint.currentScopeId();
    Object snapshot = Taint.captureContext();
    Taint.closeScope();

    Taint.restoreContext(snapshot);
    long restoredId = Taint.currentScopeId();
    assertNotEquals(requestId, restoredId, "the activated scope gets its own id");
    assertEquals(requestId, Taint.inheritedScopeId(),
        "the activated scope names the request it was captured from");
    Taint.restoreContext(null);
  }

  @Test
  void aSecondHandOffNamesTheImmediatePreviousScope() {
    Taint.openScope();
    long requestId = Taint.currentScopeId();
    Taint.restoreContext(Taint.captureContext()); // worker A: restored from the request
    long firstHopId = Taint.currentScopeId();
    assertNotEquals(requestId, firstHopId);
    assertEquals(requestId, Taint.inheritedScopeId());

    Taint.restoreContext(Taint.captureContext()); // worker B: captured A's restored scope
    assertEquals(firstHopId, Taint.inheritedScopeId(),
        "a chained hand-off names the frame it was captured from, not the original request");
    Taint.closeScope();
    assertEquals(0L, Taint.inheritedScopeId());
  }
}
