package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.api.util.ThreadStacks;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * What reading the current thread's stack costs, and why the caller search is bounded.
 *
 * <p>Stack depth is the variable that matters, so it is an explicit {@code @Param}. Each reading
 * happens at the bottom of a chain of {@code depth} distinct classes, reached through an interface
 * call: every level invokes a different type, so no call in the chain can be inlined away. That is
 * the one honest way to measure "a stack this deep" — the often-used alternative, a recursive method
 * calling itself, is monomorphic and the JIT inlines the whole descent, after which the reading
 * happens at the frame depth of one method, not {@code depth}.
 *
 * <p>Each chain ends in a leaf that performs many readings in a loop, so the per-reading cost is
 * isolated from the chain's own dispatch. Two rows are therefore comparable at the same depth:
 * {@link #firstExternal} against {@link #rawThrowable} is the effect of the bounded walk, and
 * {@link #threadStacksCapture} against them shows what a full read costs. The chain's own dispatch
 * cost is visible as the gap to {@link #emptyChain}, which recurses without reading anything.
 *
 * <p>Run through {@link ThreadStacksBenchmarkRunner} on the module's test classpath, never
 * {@code exec:java}: JMH's forked runner needs a real classpath, and the Maven JVM's own stack
 * sits underneath every measurement under {@code exec:java}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Thread)
public class ThreadStacksBenchmark {

  /** Readings performed at the chain's bottom per invocation. */
  private static final int READS = 100;

  /** An unbounded search budget: the search may walk the whole stack. */
  private static final int WHOLE_STACK = 0;

  /** Keeps the answers alive: the JIT cannot prove the work is dead. */
  private static final AtomicLong BLACKHOLE = new AtomicLong();

  /** The depth of the chain each reading runs at. */
  @Param({"8", "40", "200", "600"})
  public int depth;

  private Link readFirstExternal;
  private Link readCapture;
  private Link readDepth;
  private Link readThrowable;
  private Link readNothing;
  private Link readSkippingSearch;
  private Link readAtDepthWithDefaultBudget;

  /** A class in the chain: every level is a different class, so none is inlined. */
  private interface Link {
    long call();
  }

  /** What the bottom of the chain does, {@link #READS} times. */
  private interface Reads {
    long run();
  }

  @Setup
  public void setUp() {
    readFirstExternal = chain(depth, new Reads() {
      @Override
      public long run() {
        long sum = 0;
        for (int i = 0; i < READS; i++) {
          sum += ThreadStacks.firstExternal("com.example.Target") != null ? 1 : 0;
        }
        return sum;
      }
    });
    readCapture = chain(depth, new Reads() {
      @Override
      public long run() {
        long sum = 0;
        for (int i = 0; i < READS; i++) {
          sum += ThreadStacks.capture().length;
        }
        return sum;
      }
    });
    readDepth = chain(depth, new Reads() {
      @Override
      public long run() {
        long sum = 0;
        for (int i = 0; i < READS; i++) {
          sum += ThreadStacks.depth();
        }
        return sum;
      }
    });
    readThrowable = chain(depth, new Reads() {
      @Override
      public long run() {
        long sum = 0;
        for (int i = 0; i < READS; i++) {
          sum += new Throwable().getStackTrace().length;
        }
        return sum;
      }
    });
    readNothing = chain(depth, new Reads() {
      @Override
      public long run() {
        long sum = 0;
        for (int i = 0; i < READS; i++) {
          sum += i;
        }
        return sum;
      }
    });
    readSkippingSearch = chain(depth, new Reads() {
      @Override
      public long run() {
        long sum = 0;
        for (int i = 0; i < READS; i++) {
          // A target that is absent, so every frame is visited: the worst case for the bounded
          // search, and the shape a finding inside a woven JDK class produces.
          sum +=
              ThreadStacks.firstExternal("com.example.Absent", WHOLE_STACK) != null ? 1 : 0;
        }
        return sum;
      }
    });
    readAtDepthWithDefaultBudget = chain(depth, new Reads() {
      @Override
      public long run() {
        long sum = 0;
        for (int i = 0; i < READS; i++) {
          // The shipped form of the same absent-target search: the default budget caps it.
          sum += ThreadStacks.firstExternal("com.example.Absent") != null ? 1 : 0;
        }
        return sum;
      }
    });
  }

  /** Builds a {@code depth}-class chain whose bottom runs {@code reads}. */
  private static Link chain(int depth, Reads reads) {
    Link current =
        new Link() {
          @Override
          public long call() {
            return reads.run();
          }
        };
    for (int i = 1; i < depth; i++) {
      Link next = current;
      current =
          new Link() {
            @Override
            public long call() {
              return next.call();
            }
          };
    }
    return current;
  }

  private static long blackholed(Link link) {
    long answer = link.call();
    BLACKHOLE.lazySet(answer);
    return answer;
  }

  /** The shipped hot path: bounded, early-terminated caller search, answer near the top. */
  @Benchmark
  public long firstExternal() {
    return blackholed(readFirstExternal);
  }

  /**
   * The worst case for the bounded search: the target is absent and every frame above is
   * infrastructure, so each read visits the whole stack. The default budget is not in play here;
   * {@link #firstExternalBoundedByBudget} is the shipped form of this shape.
   */
  @Benchmark
  public long firstExternalAnswerAtBottom() {
    return blackholed(readSkippingSearch);
  }

  /** The bounded search with the shipped default budget, on the absent-target stack. */
  @Benchmark
  public long firstExternalBoundedByBudget() {
    return blackholed(readAtDepthWithDefaultBudget);
  }

  /** Every frame, through the shared reader. */
  @Benchmark
  public long threadStacksCapture() {
    return blackholed(readCapture);
  }

  /** Depth only: no frames built on Java 9+, a full capture on Java 8. */
  @Benchmark
  public long threadStacksDepth() {
    return blackholed(readDepth);
  }

  /** The full trace with no reader: the Java 8 path, and what the bounded search replaces. */
  @Benchmark
  public long rawThrowable() {
    return blackholed(readThrowable);
  }

  /** The chain with no reading at all: the dispatch cost every other row also pays. */
  @Benchmark
  public long emptyChain() {
    return blackholed(readNothing);
  }

  /** The per-frame skip rule on a JDK frame: the common case, two prefix checks. */
  @Benchmark
  public boolean isInfrastructureJdkFrame() {
    return ThreadStacks.isInfrastructure("java.lang.String");
  }

  /**
   * The same rule on an application frame: it falls through every prefix check, which is the
   * expensive half of a scan.
   */
  @Benchmark
  public boolean isInfrastructureApplicationFrame() {
    return ThreadStacks.isInfrastructure("com.example.app.OrderService");
  }
}
