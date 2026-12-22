package com.github.cc11001100.weavergirl.core.bench;

import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.ChainedOptionsBuilder;
import org.openjdk.jmh.runner.options.OptionsBuilder;

/**
 * Runs {@link ThreadStacksBenchmark} in its own JVM with real forks.
 *
 * <p>The shared {@code InterceptorBenchmarkRunner} runs in-process ({@code forks=0}) because JMH's
 * forked runner does not assemble its classpath under {@code exec:java}. That is fine for
 * deterministic components, and wrong for this benchmark: a stack walk measures the stack it
 * stands on, and the Maven JVM's own stack under {@code exec:java} is far deeper than any
 * application's, which adds a constant to every row and hides the thing being measured. Forked
 * runs get a plain JVM whose stack is the benchmark's own.
 *
 * <pre>
 *   java -cp &lt;test-classpath&gt; \
 *     com.github.cc11001100.weavergirl.core.bench.ThreadStacksBenchmarkRunner
 * </pre>
 *
 * The classpath is the module's test classpath; {@code mvn dependency:build-classpath} plus the
 * reactor's {@code target/classes} directories prints exactly that.
 */
public final class ThreadStacksBenchmarkRunner {

  private ThreadStacksBenchmarkRunner() {}

  public static void main(String[] args) throws Exception {
    int warmup = Integer.getInteger("jmh.wi", 3);
    int iterations = Integer.getInteger("jmh.i", 5);
    int forks = Integer.getInteger("jmh.f", 1);
    ChainedOptionsBuilder builder =
        new OptionsBuilder()
            .include(ThreadStacksBenchmark.class.getSimpleName())
            .warmupIterations(warmup)
            .measurementIterations(iterations)
            .forks(forks);
    String depth = System.getProperty("jmh.depth");
    if (depth != null && !depth.isEmpty()) {
      builder.param("depth", depth);
    }
    String include = System.getProperty("jmh.include");
    if (include != null && !include.isEmpty()) {
      builder.include(include);
    }
    // -Djmh.prof=gc measures allocation per operation, which is invisible in an avgt score:
    // a helper that allocates 100 bytes but is fast can still be the reason a request path
    // produces garbage. -Djmh.prof=lprof adds the JIT profile.
    String prof = System.getProperty("jmh.prof");
    if (prof != null && !prof.isEmpty()) {
      builder.addProfiler(prof);
    }
    new Runner(builder.build()).run();
  }
}
