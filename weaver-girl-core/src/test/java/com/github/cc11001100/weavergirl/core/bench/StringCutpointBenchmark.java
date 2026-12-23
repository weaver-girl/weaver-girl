package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.api.taint.Taint;
import com.github.cc11001100.weavergirl.api.taint.TaintBridge;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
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
 * The string operations an IAST engine weaves and a request calls millions of times.
 *
 * <p>Each benchmark is the real JDK method (the agent weaves {@code java.lang.String} itself),
 * not a stand-in. The parameter {@code scope} selects whether a request scope is open, which is
 * the difference between "the advice returns immediately" and "the advice merges slices":
 *
 * <ul>
 *   <li>{@code none} — no scope: every helper answers "nothing to propagate" on its first check.
 *   <li>{@code clean} — a scope is open and the operands carry no mark: the answer is still
 *       "nothing", but the lookup now walks the scope.
 *   <li>{@code marked} — the resultant string is marked, so the propagation path actually runs.
 * </ul>
 *
 * <p>A {@link String#intern} of the workload would let the JIT fold the loop away; the operands are
 * rebuilt each invocation from a volatile source so the work stays real. Results are consumed by a
 * {@link AtomicLong} the JIT cannot prove dead.
 *
 * <p>Run with {@code -Pbench -Djmh.include=StringCutpointBenchmark}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 1)
@State(Scope.Thread)
public class StringCutpointBenchmark {

  /** Keeps the results alive: the JIT cannot prove this is dead. */
  private static final AtomicLong BLACKHOLE = new AtomicLong();

  /** A volatile source so the operand is not a compile-time constant. */
  private static volatile String SOURCE = "abcdefghijklmnopqrstuvwxyz0123456789";

  /** Which scope shape the run models; see the class javadoc. The agent is attached by the runner. */
  @Param({"none", "clean", "marked"})
  public String scope;

  private boolean openScope;

  @Setup(Level.Trial)
  public void setUp() {
    if (!"none".equals(scope)) {
      Taint.openScope();
      if ("marked".equals(scope)) {
        // A distinct instance, so starting a mark on it does not affect a constant elsewhere.
        String marked = new String(SOURCE);
        TaintBridge.tag(marked, TaintBridge.PARAMETER_PREFIX + "bench");
        SOURCE = marked;
      }
      openScope = true;
    }
  }

  @TearDown(Level.Trial)
  public void tearDown() {
    if (openScope) {
      Taint.closeScope();
    }
  }

  /**
   * A marked source makes every result a distinct identity, and the scope's identity map would grow
   * by one entry per call — the measurement would then be dominated by an unbounded map instead of
   * the propagation. In {@code marked} mode the scope is therefore reopened every {@link #ROTATE}
   * calls, which is also the shape a real deployment has (one scope per request).
   */
  private static final int ROTATE = 4096;

  private int sinceRotate;

  private void maybeRotate() {
    if (!"marked".equals(scope)) {
      return;
    }
    if (++sinceRotate < ROTATE) {
      return;
    }
    sinceRotate = 0;
    Taint.closeScope();
    Taint.openScope();
    String marked = new String(SOURCE);
    TaintBridge.tag(marked, TaintBridge.PARAMETER_PREFIX + "bench");
    SOURCE = marked;
  }

  @Benchmark
  public int substring() {
    maybeRotate();
    return SOURCE.substring(2, 10).length();
  }

  @Benchmark
  public int indexOf() {
    maybeRotate();
    return SOURCE.indexOf('q');
  }

  @Benchmark
  public int replaceAll() {
    maybeRotate();
    return SOURCE.replaceAll("ab", "cd").length();
  }

  @Benchmark
  public int split() {
    maybeRotate();
    return SOURCE.split("5").length;
  }

  @Benchmark
  public int concat() {
    maybeRotate();
    return ("x-" + SOURCE).length();
  }

  @Benchmark
  public int replace() {
    maybeRotate();
    return SOURCE.replace('a', 'b').length();
  }

  @Benchmark
  public int trim() {
    maybeRotate();
    return ("  " + SOURCE + "  ").trim().length();
  }

  @Benchmark
  public int toCharArray() {
    maybeRotate();
    return SOURCE.toCharArray().length;
  }

  @Benchmark
  public int toUpperCase() {
    maybeRotate();
    return SOURCE.toUpperCase().length();
  }

  @Benchmark
  public int join() {
    maybeRotate();
    return String.join(",", SOURCE, "x").length();
  }

  @Benchmark
  public int format() {
    maybeRotate();
    return String.format("[%s]", SOURCE).length();
  }

  /** {@code String.repeat} is Java 11+, and this module compiles as Java 8: go through reflection. */
  @Benchmark
  public int repeat() throws Exception {
    maybeRotate();
    java.lang.reflect.Method m = String.class.getMethod("repeat", int.class);
    return ((String) m.invoke(SOURCE, 2)).length();
  }

  /** The builder loop an application actually writes: one append per iteration, in a request. */
  @Benchmark
  public int builderAppendLoop() {
    maybeRotate();
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < 40; i++) {
      sb.append(SOURCE);
    }
    return sb.toString().length();
  }

  /** The builder a request builds from scratch, then reads once. */
  @Benchmark
  public int builderAppendOnce() {
    maybeRotate();
    StringBuilder sb = new StringBuilder();
    sb.append("select * from t where id = ").append(SOURCE);
    return sb.toString().length();
  }

  @Benchmark
  public int bufferAppendOnce() {
    maybeRotate();
    StringBuffer sb = new StringBuffer();
    sb.append("select * from t where id = ").append(SOURCE);
    return sb.toString().length();
  }

  @Benchmark
  public int builderInsert() {
    maybeRotate();
    StringBuilder sb = new StringBuilder(SOURCE);
    sb.insert(0, "prefix-");
    return sb.toString().length();
  }

  @Benchmark
  public int builderDelete() {
    maybeRotate();
    StringBuilder sb = new StringBuilder(SOURCE);
    sb.delete(0, 4);
    return sb.toString().length();
  }

  @Benchmark
  public int builderReverse() {
    maybeRotate();
    StringBuilder sb = new StringBuilder(SOURCE);
    sb.reverse();
    return sb.toString().length();
  }

  @Benchmark
  public int builderReplace() {
    maybeRotate();
    StringBuilder sb = new StringBuilder(SOURCE);
    sb.replace(0, 4, "zzzz");
    return sb.toString().length();
  }

  @Benchmark
  public int builderSubstring() {
    maybeRotate();
    return new StringBuilder(SOURCE).substring(4).length();
  }

  @Benchmark
  public int indexOfString() {
    maybeRotate();
    return SOURCE.indexOf("q");
  }
}
