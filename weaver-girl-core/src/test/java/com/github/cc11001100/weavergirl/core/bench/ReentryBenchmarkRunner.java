package com.github.cc11001100.weavergirl.core.bench;

import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;

/**
 * Runs only the reentry-chain benchmarks of {@link StringCutpointBenchmark} in a forked JVM with
 * the agent, which is what the smoke guard in {@code StringCutpointBenchmarkSmokeTest} needs.
 *
 * <p>It exists because two things are easy to get wrong: the {@code -javaagent} must be on the
 * <em>fork's</em> JVM arguments (an in-process run would measure the Maven JVM, which has no
 * agent), and the include pattern must select the {@code reentry*} methods only, so a smoke run
 * costs seconds instead of minutes.
 *
 * <pre>
 *   java -Dagent.jar=/path/to/weaver-girl-agent.jar -Djmh.wi=1 -Djmh.i=1 \
 *       -cp 'target/test-classes:...' ReentryBenchmarkRunner
 * </pre>
 */
public final class ReentryBenchmarkRunner {

  private ReentryBenchmarkRunner() {}

  public static void main(String[] args) throws Exception {
    String agent = System.getProperty("agent.jar", "");
    org.openjdk.jmh.runner.options.ChainedOptionsBuilder builder =
        new OptionsBuilder()
            // A plain method-name pattern by default (the reentry cases); pass
            // -Djmh.include=.* to measure the whole StringCutpointBenchmark for a drift check.
            .include("StringCutpointBenchmark." + System.getProperty("jmh.include", "reentry*"))
            .warmupIterations(Integer.getInteger("jmh.wi", 1))
            .measurementIterations(Integer.getInteger("jmh.i", 2))
            .forks(Integer.getInteger("jmh.f", 1))
            .resultFormat(org.openjdk.jmh.results.format.ResultFormatType.TEXT);
    // Optional narrowing of the @Param set (the benchmark's scope). A drift check that alternates
    // two builds must compare the same scopes only, and a one-scope run is a third of the cost;
    // the value is a comma list, e.g. -Djmh.scope=marked,none.
    String scopes = System.getProperty("jmh.scope", "");
    if (!scopes.isEmpty()) {
      builder.param("scope", scopes.split(","));
    }
    String profiler = System.getProperty("jmh.prof", "");
    if (!profiler.isEmpty()) {
      for (String name : profiler.split(",")) {
        builder.addProfiler(name.trim());
      }
    }
    String out = System.getProperty("jmh.out");
    if (out != null && !out.isEmpty()) {
      builder.result(out);
    }
    if (!agent.isEmpty()) {
      // The agent resolves its built-in plugins from a plugins/ directory beside the jar. A tree
      // whose agent jar sits elsewhere (an A/B copy, a detached checkout) passes the directory
      // explicitly; the default is the options a normal in-tree run needs.
      String agentOptions = System.getProperty("agent.arg", "taint=true");
      builder.jvmArgsAppend("-javaagent:" + agent + "=" + agentOptions);
    } else {
      // Not an error: this is the "unwoven floor" mode the smoke test measures against.
      System.out.println("No -Dagent.jar: running with NO agent (the unforked baseline)");
    }
    Options options = builder.build();
    new Runner(options).run();
  }
}
