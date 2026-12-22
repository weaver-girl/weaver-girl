package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.api.context.ContextSnapshot;
import com.github.cc11001100.weavergirl.api.context.ContextScope;
import com.github.cc11001100.weavergirl.api.context.GlobalContext;
import com.github.cc11001100.weavergirl.api.context.ThreadContext;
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
import org.openjdk.jmh.annotations.Warmup;

/**
 * The context hand-off a thread pool task pays: snapshot the submitting thread's state, restore it
 * on the worker, then unwind.
 *
 * <p>{@code ContextSnapshot.capture()} runs on every submission (the executor wrappers call it),
 * and {@code ContextScope} on every restore. This measures both, plus the empty-state shape a
 * request-free task sees.
 *
 * <p>Run with {@code -Djmh.include=ContextPropagationBenchmark}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Thread)
public class ContextPropagationBenchmark {

  /** Whether the submitting thread carries a trace-style context value or a taint scope. */
  @Param({"bare", "withValue", "withScope"})
  public String shape;

  @Setup(Level.Trial)
  public void setUp() {
    if (shape.equals("withValue")) {
      ThreadContext.put("request", "abc-123");
    }
    if (shape.equals("withScope")) {
      // A request scope with a few marked values: the shape a taint-heavy request hands off.
      com.github.cc11001100.weavergirl.api.taint.Taint.openScope();
      for (int i = 0; i < 32; i++) {
        com.github.cc11001100.weavergirl.api.taint.Taint.tag(
            new String("v" + i), com.github.cc11001100.weavergirl.api.taint.Taint.PARAMETER_PREFIX + "p" + i);
      }
    }
  }

  /** Snapshotting the submitting thread: the per-submission cost. */
  @Benchmark
  public ContextSnapshot capture() {
    return ContextSnapshot.capture();
  }

  /** Snapshot plus restore plus unwind: what a wrapped executor task pays in total. */
  @Benchmark
  public Object captureRestoreClose() {
    ContextSnapshot snapshot = ContextSnapshot.capture();
    ContextScope scope = snapshot.activate();
    try {
      GlobalContext.put("worker", "x");
    } finally {
      scope.close();
    }
    return scope;
  }

  /** Each default propagator's capture on its own: which one dominates the snapshot. */
  @Benchmark
  public Object captureThreadContext() {
    return new com.github.cc11001100.weavergirl.api.context.ThreadContextPropagator().capture();
  }

  @Benchmark
  public Object captureTracer() {
    return new com.github.cc11001100.weavergirl.api.context.TracerPropagator().capture();
  }

  @Benchmark
  public Object captureTenant() {
    return new com.github.cc11001100.weavergirl.api.context.TenantContextPropagator().capture();
  }

  @Benchmark
  public Object captureMdc() {
    return new com.github.cc11001100.weavergirl.api.context.MdcPropagator().capture();
  }

  @Benchmark
  public Object captureTaint() {
    return new com.github.cc11001100.weavergirl.api.context.TaintContextPropagator().capture();
  }

  /** The two snapshots a scope takes (activate + the worker's own) and the unwind. */
  @Benchmark
  public Object activateOnly() {
    ContextSnapshot snapshot = ContextSnapshot.capture();
    ContextScope scope = snapshot.activate();
    scope.close();
    return scope;
  }

  /** The registry lookup alone, to separate it from the propagator work. */
  @Benchmark
  public int registrySize() {
    return com.github.cc11001100.weavergirl.api.context.ContextPropagatorRegistry.getAll().size();
  }
}
