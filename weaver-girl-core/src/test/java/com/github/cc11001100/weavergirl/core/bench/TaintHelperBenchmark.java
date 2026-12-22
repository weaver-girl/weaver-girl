package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.api.taint.Taint;
import com.github.cc11001100.weavergirl.api.taint.TaintBridge;
import com.github.cc11001100.weavergirl.api.taint.TaintPropagation;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * The taint engine's bottom layer as a request reaches it: the helpers every woven advice calls
 * before it touches a value.
 *
 * <p>{@code StringCutpointBenchmark} measures the woven JDK methods end to end (the agent must be
 * attached). This one measures the helpers themselves, in-process, so a change to a helper shows
 * as its own delta instead of being buried under the advice's dispatch. Three shapes a request
 * actually produces:
 *
 * <ul>
 *   <li>{@code none} — no scope open: the "is there anything to do" gate.
 *   <li>{@code clean} — a scope is open and the values are unmarked.
 *   <li>{@code marked} — the values carry a source, so every table is probed.
 * </ul>
 *
 * <p>Run with {@code -Djmh.include=TaintHelperBenchmark}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Thread)
public class TaintHelperBenchmark {

  /** Which scope shape this iteration runs under. */
  @Param({"none", "clean", "marked"})
  public String shape;

  private String marked;
  private String clean;
  private boolean scopeOpen;

  @Setup(Level.Trial)
  public void open() {
    marked = new String("weaver-girl-bench-marked-value");
    clean = new String("weaver-girl-bench-clean-value");
    if (shape.equals("none")) {
      return;
    }
    Taint.openScope();
    scopeOpen = true;
    if (shape.equals("marked")) {
      Taint.tag(marked, Taint.PARAMETER_PREFIX + "bench");
    }
  }

  @TearDown(Level.Trial)
  public void close() {
    if (scopeOpen) {
      Taint.closeScope();
    }
  }

  /** The first check every taint advice makes. */
  @Benchmark
  public boolean hasScope() {
    return TaintBridge.hasScope();
  }

  /** The "does this value carry anything" gate on an unmarked value. */
  @Benchmark
  public boolean hasAnyMark_clean() {
    return TaintBridge.hasAnyMark(clean);
  }

  /** The same gate on a marked value (a real hit). */
  @Benchmark
  public boolean hasAnyMark_marked() {
    return TaintBridge.hasAnyMark(marked);
  }

  /** The full merged-slice lookup, on the unmarked value. */
  @Benchmark
  public Object lookup_clean() {
    return TaintBridge.lookup(clean);
  }

  /** The re-entrancy guard every advice enters and leaves. */
  @Benchmark
  public boolean tryEnterLeave() {
    boolean entered = TaintBridge.tryEnter();
    TaintBridge.leave();
    return entered;
  }

  /** The propagation entry a woven {@code String.substring} reaches on entry. */
  @Benchmark
  public void propagateSubstring_onClean() {
    TaintPropagation.propagateSubstring(clean, clean, 0, clean.length());
  }

  /** The propagation entry a woven {@code StringBuilder.append} reaches. */
  @Benchmark
  public void propagateAppend_onClean() {
    TaintPropagation.propagateAppend(new StringBuilder(), clean, 0);
  }
}
