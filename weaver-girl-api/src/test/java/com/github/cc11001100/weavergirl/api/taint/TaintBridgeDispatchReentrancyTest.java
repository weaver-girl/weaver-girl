package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * R5: an observer whose own work reaches a sink must not recurse.
 *
 * <p>An IAST observer does real work inside {@code onFinding} — rendering the argument, turning it
 * into a finding, shipping it. Some of that work is itself a sink (a JDBC syntax-error path the
 * probe observes, a string that gets formatted and checked). Without a guard around the dispatch,
 * that nested observation dispatches the observer again, and around it goes until the stack
 * overflows. The guard reports the outer flow and drops the nested one; a genuine sequential finding
 * still reports, because the depth returns to zero before the next call site runs.
 */
class TaintBridgeDispatchReentrancyTest {

  private TaintBridge.SinkObserver observer;

  @AfterEach
  void tearDown() {
    if (observer != null) {
      TaintBridge.removeObserver(observer);
      observer = null;
    }
    Taint.closeScope();
  }

  @Test
  void anObserverWhoseWorkHitsASinkDoesNotRecurse() {
    final List<String> seen = new ArrayList<>();
    final int[] depth = {0};
    observer =
        (source, sinkKind, argument, start, end) -> {
          seen.add(sinkKind + ":" + source);
          depth[0]++;
          try {
            if (depth[0] > 200) {
              throw new IllegalStateException("dispatch recursed: " + depth[0]);
            }
            // The observer's own reporting work reaches a sink again: the same tainted value
            // emitted for the same sink from inside the dispatch.
            if (seen.size() < 5) {
              TaintBridge.emit("observer-report", argument);
            }
          } finally {
            depth[0]--;
          }
        };
    TaintBridge.addObserver(observer);

    Taint.openScope();
    String tainted = "SELECT * FROM users WHERE name = 'x'";
    Taint.tag(tainted, "http.parameter:q");
    TaintBridge.emit("sql", tainted);

    assertEquals(
        1,
        seen.size(),
        "the outer dispatch reports the flow and the nested observation is dropped: " + seen);
  }

  @Test
  void aSequentialObservationAfterTheOuterOneStillReports() {
    final List<String> seen = new ArrayList<>();
    observer =
        (source, sinkKind, argument, start, end) -> {
          seen.add(sinkKind + ":" + source);
          // One level of nested work, then return.
          if (seen.size() == 1) {
            TaintBridge.emit("observer-report", argument);
          }
        };
    TaintBridge.addObserver(observer);

    Taint.openScope();
    String first = "first";
    String second = "second";
    Taint.tag(first, "http.parameter:a");
    Taint.tag(second, "http.parameter:b");
    TaintBridge.emit("sql", first);
    TaintBridge.emit("sql", second);

    // Both outer emissions report; the nested one between them does not.
    assertEquals(2, seen.size(), "the guard must not suppress a later genuine finding: " + seen);
  }
}
