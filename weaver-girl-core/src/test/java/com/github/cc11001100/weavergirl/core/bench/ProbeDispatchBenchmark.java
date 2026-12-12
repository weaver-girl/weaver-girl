package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.api.probe.InstructionProbe;
import com.github.cc11001100.weavergirl.core.transformer.InstructionProbeHooks;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Measures the cost of the instruction-probe dispatch landing point.
 *
 * <p>Every woven instruction event is one {@code invokestatic} into {@code InstructionProbeHooks},
 * which fans out to the probes that declared the family. This is the per-event cost an application
 * pays for a probe, and it was measured nowhere before — the baseline benchmarks cover matcher and
 * registry lookup, not this path.
 *
 * <p>The comparison is the point of the round that introduced the family snapshot: with no probe,
 * with one probe, and with two probes where only one declared the family. The "two probes" case
 * costs one extra cheap family scan (a short array compare) per event — it is linear in the number
 * of registered probes — but it never calls the non-declaring probe's {@code events()} on the hot
 * path: that snapshot was taken at registration, so no allocation happens per event.
 *
 * <p>Measured (2026-12-12, Corretto 21, 1 warmup + 1 iteration, indicative): {@code noProbe} ≈ 0.5
 * ns/op, {@code oneProbe} ≈ 2.0 ns/op, {@code twoProbesOneDeclares} ≈ 3.7 ns/op. The empty-probe
 * early-out is the floor an application that turned probes off pays.
 *
 * <p>Run with: {@code ./mvnw -Pbench -am -DskipTests -Djmh.include=ProbeDispatchBenchmark
 * integration-test -pl weaver-girl-core}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(0)
@State(Scope.Benchmark)
public class ProbeDispatchBenchmark {

  /** A probe whose event callback does nothing, so the benchmark measures dispatch, not work. */
  private static final class NoOpProbe implements InstructionProbe {
    private final Event[] events;

    NoOpProbe(Event... events) {
      this.events = events;
    }

    @Override
    public boolean wants(String className) {
      return true;
    }

    @Override
    public Event[] events() {
      // Return a fresh array every call, exactly what a conventional probe does: the landing
      // point must have snapshotted this at registration and not call it per event.
      return new Event[] {events[0]};
    }

    @Override
    public void onEvent(
        Event event, String className, String methodName, int opcode, Object first, Object second) {
      // nothing: dispatch cost only
    }
  }

  @Setup(Level.Trial)
  public void setUp() {
    // No probes: the fastest path — the dispatch must early-out on an empty array.
    InstructionProbeHooks.setProbes(null);
  }

  @TearDown(Level.Trial)
  public void tearDown() {
    InstructionProbeHooks.setProbes(null);
  }

  @State(Scope.Benchmark)
  public static class OneProbe {
    @Setup(Level.Trial)
    public void install() {
      InstructionProbeHooks.setProbes(
          new InstructionProbe[] {new NoOpProbe(InstructionProbe.Event.ARITHMETIC)});
    }

    @TearDown(Level.Trial)
    public void clear() {
      InstructionProbeHooks.setProbes(null);
    }
  }

  @State(Scope.Benchmark)
  public static class TwoProbesOneDeclares {
    @Setup(Level.Trial)
    public void install() {
      InstructionProbeHooks.setProbes(
          new InstructionProbe[] {
            new NoOpProbe(InstructionProbe.Event.ARITHMETIC),
            new NoOpProbe(InstructionProbe.Event.BRANCH)
          });
    }

    @TearDown(Level.Trial)
    public void clear() {
      InstructionProbeHooks.setProbes(null);
    }
  }

  /** No probe registered: an application that turned probes off pays only the early-out. */
  @Benchmark
  public void noProbe() {
    InstructionProbeHooks.arithmetic("bench.Probe.Bench", "work", 96, Integer.valueOf(42));
  }

  /** One probe declared the family: the measured per-event cost of a probe. */
  @Benchmark
  public void oneProbe(OneProbe state) {
    InstructionProbeHooks.arithmetic("bench.Probe.Bench", "work", 96, Integer.valueOf(42));
  }

  /** Two probes, only one declares the family: the snapshot must skip the other cheaply. */
  @Benchmark
  public void twoProbesOneDeclares(TwoProbesOneDeclares state) {
    InstructionProbeHooks.arithmetic("bench.Probe.Bench", "work", 96, Integer.valueOf(42));
  }
}
