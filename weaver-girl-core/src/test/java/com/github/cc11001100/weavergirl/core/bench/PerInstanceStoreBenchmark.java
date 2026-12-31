package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.core.PerInstanceStore;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * {@code PerInstanceStore.getOrCreate} on the hot path: each instance-bound interception asks it
 * for the target's per-instance context.
 *
 * <p>The benchmark state is one long-lived target, which is the case every request after warm-up
 * hits, so the number shows the cost of a store lookup that finds an existing entry — the one the
 * advice pays on every call. Allocating a fresh key per lookup is what that cost is made of.
 *
 * <p>Run with {@code -Djmh.include=PerInstanceStoreBenchmark}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Thread)
public class PerInstanceStoreBenchmark {

  private Object target;

  @Setup
  public void setUp() {
    target = new Object();
    PerInstanceStore.getOrCreate(target);
  }

  /** The store lookup a per-target advice performs: an entry that already exists. */
  @Benchmark
  public Object getOrCreate_existing() {
    return PerInstanceStore.getOrCreate(target);
  }

  /** The control: what the same identity lookup would cost through a plain CHM. */
  @Benchmark
  public Object plainIdentityMap_get() {
    return HOLDER.get(target);
  }

  private static final java.util.IdentityHashMap<Object, Object> HOLDER =
      new java.util.IdentityHashMap<Object, Object>();
}
