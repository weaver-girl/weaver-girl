package com.github.cc11001100.weavergirl.core.bench;

import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;

/**
 * Runs {@link StringCutpointBenchmark}. The agent is attached by the JVM the benchmark forks,
 * which is why this class takes the jar path from a system property and appends it to the fork's
 * arguments.
 *
 * <pre>
 *   mvn -Pbench -DskipTests -Djmh.include=StringCutpointBenchmark* \
 *       -Dagent.jar=/path/to/weaver-girl-agent.jar integration-test -pl weaver-girl-core
 * </pre>
 */
public final class StringCutpointRunner {

  private StringCutpointRunner() {}

  public static void main(String[] args) throws Exception {
    String agent = System.getProperty("agent.jar", "");
    org.openjdk.jmh.runner.options.ChainedOptionsBuilder builder =
        new OptionsBuilder().include("StringCutpointBenchmark");
    if (!agent.isEmpty()) {
      builder.jvmArgsAppend("-javaagent:" + agent + "=taint=true");
    } else {
      System.out.println("No -Dagent.jar: running with NO agent (the unforked baseline)");
    }
    String include = System.getProperty("jmh.include");
    if (include != null && !include.isEmpty()) {
      builder.include(include);
    }
    Options options = builder.build();
    new Runner(options).run();
  }
}
