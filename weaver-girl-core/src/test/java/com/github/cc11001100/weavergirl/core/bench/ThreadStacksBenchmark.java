package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.api.util.ThreadStacks;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Level;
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

  /** Accepts the first non-JDK frame; answers with the element it found (as any caller would). */
  private static final com.github.cc11001100.weavergirl.api.util.ThreadStacks.FrameFilter NAME_ONLY =
      new com.github.cc11001100.weavergirl.api.util.ThreadStacks.FrameFilter() {
        @Override
        public boolean accept(String className, String methodName) {
          return !ThreadStacks.isInfrastructure(className);
        }
      };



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
  private Link readRealBottomAnswer;
  private Link readNonCapturingSearch;
  private Link readBoundedCapture;
  private Link readFirstExternalName;

  /** Accepts every frame: a non-capturing filter, so the walk allocates no predicate at all. */
  private static final ThreadStacks.FrameFilter ACCEPT_FIRST =
      new ThreadStacks.FrameFilter() {
        @Override
        public boolean accept(String className, String methodName) {
          return true;
        }
      };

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
    readRealBottomAnswer = chain(depth, new Reads() {
      @Override
      public long run() {
        long sum = 0;
        for (int i = 0; i < READS; i++) {
          // The real shape of a caller search: the skip rules walk past a few frames (the
          // interceptor, its helpers) before the answer. The chain's own anonymous classes stand
          // in for those first frames, so the walk stops a few frames down instead of at the
          // bottom — the shape a finding's caller search reaches.
          sum += ThreadStacks.firstMatching(
              new ThreadStacks.FrameFilter() {
                @Override
                public boolean accept(String className, String methodName) {
                  return true;
                }
              }) != null ? 1 : 0;
        }
        return sum;
      }
    });
    readNonCapturingSearch = chain(depth, new Reads() {
      @Override
      public long run() {
        long sum = 0;
        for (int i = 0; i < READS; i++) {
          sum += ThreadStacks.firstMatching(ACCEPT_FIRST) != null ? 1 : 0;
        }
        return sum;
      }
    });
    readFirstExternalName = chain(depth, new Reads() {
      @Override
      public long run() {
        long sum = 0;
        for (int i = 0; i < READS; i++) {
          com.github.cc11001100.weavergirl.api.util.ThreadStacks.FrameFilter skip =
              NAME_ONLY;
          sum += com.github.cc11001100.weavergirl.api.util.ThreadStacks
                  .firstMatching(skip) != null ? 1 : 0;
        }
        return sum;
      }
    });
    readBoundedCapture = chain(depth, new Reads() {
      @Override
      public long run() {
        long sum = 0;
        for (int i = 0; i < READS; i++) {
          // A small prefix, the shape a finding needs (class/method/line of the caller).
          sum += ThreadStacks.capture(5).length;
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

  /**
   * The same search as {@link #firstExternal}, but the answer is the frame's class NAME — the
   * walker never builds a {@code StackTraceElement}.
   *
   * <p>The pair isolates where the allocation goes: {@code firstExternal} allocates ~1.1 KB per
   * read, and this form allocates whatever is left when no element is built. The difference is
   * the element and its three strings, which is why it is not "an element per read" but a
   * per-frame materialisation inside the walker.
   */
  @Benchmark
  public long firstExternalNameOnly() {
    return blackholed(readFirstExternalName);
  }

  /** Every frame, through the shared reader. */
  @Benchmark
  public long threadStacksCapture() {
    return blackholed(readCapture);
  }

  /** A bounded prefix of the stack (five frames): the shape a finding actually reads. */
  @Benchmark
  public long threadStacksBoundedCapture() {
    return blackholed(readBoundedCapture);
  }

  /**
   * A caller search whose answer is a few frames down (the shape a finding reaches): the walk
   * stops early, which is what the bounded walker exists for.
   */
  @Benchmark
  public long firstMatchingShallowAnswer() {
    return blackholed(readRealBottomAnswer);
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

  /** A caller search with a non-capturing filter: no predicate allocation per read. */
  @Benchmark
  public long firstMatchingNonCapturingFilter() {
    return blackholed(readNonCapturingSearch);
  }

  /** The chain with no reading at all: the dispatch cost every other row also pays. */
  @Benchmark
  public long emptyChain() {
    return blackholed(readNothing);
  }

  /**
   * The per-frame skip rule on a JDK frame: the common case, two prefix checks.
   *
   * <p>The name comes from a rotating array rather than a literal. A literal argument is a
   * compile-time constant, the JIT folds the whole call to a {@code true} constant, and an earlier
   * version of this row measured 0.26 ns — the answer, not the rule.
   */
  @Benchmark
  public boolean isInfrastructureJdkFrame(IsInfState st) {
    // The cursor is advanced FROM the result, so this call depends on the previous one and the
    // JIT cannot hoist the volatile read or fold the rule. An @Setup(Level.Invocation) counter
    // was the first attempt and cost ~21 ns on its own, which is what an earlier run of this row
    // was measuring.
    String[] names = FRAME_NAMES;
    int cursor = st.cursor;
    boolean infra = ThreadStacks.isInfrastructure(names[cursor & 3]);
    st.cursor = cursor + (infra ? 1 : 2);
    return infra;
  }

  /** The same rule on an application frame: it falls through every prefix check. */
  @Benchmark
  public boolean isInfrastructureApplicationFrame(IsInfState st) {
    String[] names = APP_NAMES;
    int cursor = st.cursor;
    boolean infra = ThreadStacks.isInfrastructure(names[cursor & 3]);
    st.cursor = cursor + (infra ? 1 : 2);
    return infra;
  }

  /** A per-benchmark cursor the JIT cannot hoist; see {@link #isInfrastructureJdkFrame}. */
  @State(Scope.Thread)
  public static class IsInfState {
    public volatile int cursor;
  }

  /** Non-constant names, so the JIT cannot fold the call. */
  private static final String[] FRAME_NAMES = {
    "java.lang.String", "javax.servlet.http.HttpServlet", "jdk.internal.reflect.Method", "sun.misc.Unsafe"
  };

  private static final String[] APP_NAMES = {
    "com.example.app.OrderService", "org.example.Billing", "net.acme.Gateway", "com.example.web.Controller"
  };
}
