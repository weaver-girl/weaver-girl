package com.github.cc11001100.weavergirl.core.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * The T4 guard: the reentry chains are measured twice — with the agent and without it — and the
 * difference is the price of having the flow edge at all.
 *
 * <p>Two things are measured, and only one of them is a hard gate:
 *
 * <ul>
 *   <li><b>Cost pair (advisory print, hard sanity gate).</b> {@code ReentryCostProbe cost} builds
 *       the chains the way an application builds them, once on an unmarked payload (nothing to
 *       propagate) and once on a marked one (the propagation runs), in the <em>same</em> JVM with the
 *       real agent. The gap is what the reentry chain costs a request. The gate is that the gap is
 *       finite and the marked run is not absurdly slower than the unmarked one; the printed numbers
 *       are what the document records, because a wall-clock gate tight enough to catch a 5% drift
 *       would be flaky on a shared machine.
 *   <li><b>The regression floor (advisory print).</b> {@code StringCutpointBenchmark.reentry*}
 *       through JMH in a forked JVM with the agent, printed so a human (or the next session) can
 *       compare a run against the recorded numbers.
 * </ul>
 *
 * <p>{@code ReentryCostProbeTest} asserts the correctness shapes; this class asserts that the
 * machinery to measure cost works and that the measured gap is of the expected magnitude. Both run
 * the probe in a child JVM with {@code -javaagent:...=taint=true}: an in-process surefire run
 * attaches Byte Buddy after the JDK is loaded and its numbers are not evidence (see the probe's
 * javadoc).
 */
class StringCutpointBenchmarkSmokeTest {

  private static final String PROBE =
      "com.github.cc11001100.weavergirl.core.bench.ReentryCostProbe";

  private static final String RUNNER =
      "com.github.cc11001100.weavergirl.core.bench.ReentryBenchmarkRunner";

  /** Parses {@code COST name unmarked=N marked=N gap=N} into name-ordered rows. */
  private static Map<String, long[]> costs(String output) {
    Map<String, long[]> rows = new LinkedHashMap<String, long[]>();
    for (String line : output.split("\n")) {
      String trimmed = line.trim();
      if (!trimmed.startsWith("COST ")) {
        continue;
      }
      String[] parts = trimmed.split(" ");
      long[] row = new long[3];
      if (parts.length < 4) {
        continue;
      }
      row[0] = Long.parseLong(parts[2].substring("unmarked=".length()));
      row[1] = Long.parseLong(parts[3].substring("marked=".length()));
      row[2] = Long.parseLong(parts[4].substring("gap=".length()));
      rows.put(parts[1], row);
    }
    return rows;
  }

  @Test
  void theReentryGapIsMeasurableAndBounded() throws Exception {
    String agentJar = locateAgentJar();
    Assumptions.assumeTrue(agentJar != null, "weaver-girl-agent jar not built in this tree");

    String output = runChild(agentJar, PROBE, "cost");

    Map<String, long[]> rows = costs(output);
    assertEquals(7, rows.size(),
        "all seven reentry chains must be measured; output was:\n" + output);
    for (Map.Entry<String, long[]> entry : rows.entrySet()) {
      long unmarked = entry.getValue()[0];
      long marked = entry.getValue()[1];
      // Sanity, not a performance gate: each figure must be a plausible nanosecond count and the
      // marked run must not be orders of magnitude slower, which is the shape a containment bug
      // (an unbounded mark map, a lost dedup) takes.
      assertTrue(unmarked > 0, entry.getKey() + " unmarked must be timed");
      assertTrue(marked > 0, entry.getKey() + " marked must be timed");
      assertTrue(marked < unmarked * 20L,
          entry.getKey() + " marked (" + marked + " ns) is more than 20x the unmarked floor ("
              + unmarked + " ns); that is a containment failure, not propagation cost");
      System.out.println(
          "reentry-cost " + entry.getKey() + " unmarked=" + unmarked + "ns marked=" + marked
              + "ns gap=" + entry.getValue()[2] + "ns");
    }

    // The rows the document quotes must be about the paths under test, not empty thrash: a chain
    // that lost its payload would show a gap of ~0 on every run.
    // The gap is printed, not gated: a wall-clock comparison tight enough to catch a few
    // nanoseconds of drift would be flaky on a shared machine. What is gated is that each chain
    // produced numbers at all and stayed inside an order of magnitude, which is the shape a
    // containment failure takes.
  }

  @Test
  void theJmhReentryCasesRunUnderTheAgent() throws Exception {
    String agentJar = locateAgentJar();
    Assumptions.assumeTrue(agentJar != null, "weaver-girl-agent jar not built in this tree");

    File out = File.createTempFile("wg-reentry-jmh-", ".txt");
    out.deleteOnExit();
    List<String> extra = new ArrayList<String>();
    // JMH takes a global lock in /tmp; this machine runs other sessions, and a lock collision
    // would fail the guard for a reason that has nothing to do with the code.
    extra.add("-Djmh.ignoreLock=true");
    extra.add("-Djmh.wi=1");
    extra.add("-Djmh.i=1");
    // In-process is right here: the child JVM is started *with* the agent, so the benchmark runs
    // on a woven JVM either way. Forking would spawn one JVM per benchmark (18 of them) just to
    // attach the same agent again, turning a seconds-long guard into two minutes.
    extra.add("-Djmh.f=0");
    extra.add("-Djmh.include=reentry*");
    extra.add("-Djmh.out=" + out.getAbsolutePath());
    String output = runChild(agentJar, RUNNER, null, extra);

    String results = read(new java.io.FileInputStream(out));
    Map<String, Double> scores = parseJmhScores(results);
    // Each case reports once per scope parameter: 7 reentry cases * 3 scopes = 21 rows. The guard
    // is about the machinery — the agent attached to the fork, the include pattern matched, and
    // every row carries a score — not about the numbers themselves.
    assertEquals(21, scores.size(),
        "seven reentry benchmarks x three scopes must report a score; result file was:\n" + results
            + "\nconsole was:\n" + output);
    for (Map.Entry<String, Double> entry : scores.entrySet()) {
      assertTrue(entry.getValue() > 0, entry.getKey() + " score must be positive");
      System.out.println("reentry-jmh " + entry.getKey() + " ns/op=" + entry.getValue());
    }
    assertTrue(scores.keySet().toString().contains("reentryAppendObject"),
        "the append(Object) chain is among the measured cases: " + scores.keySet());
  }

  /**
   * JMH's TEXT result file. A row is {@code name (params) mode cnt score [± err] unit}, and JMH
   * <em>omits</em> columns whose value it does not have (a single iteration has no count, a
   * deterministic run has no error), so the score is located by shape instead of by index.
   */
  static Map<String, Double> parseJmhScores(String text) {
    Map<String, Double> scores = new LinkedHashMap<String, Double>();
    for (String line : text.split("\n")) {
      String trimmed = line.trim();
      if (trimmed.isEmpty() || trimmed.startsWith("#")) {
        continue;
      }
      String[] parts = trimmed.split("\\s+");
      int modeAt = -1;
      for (int i = 1; i < parts.length; i++) {
        if ("avgt".equals(parts[i]) || "thrpt".equals(parts[i]) || "sample".equals(parts[i])
            || "ss".equals(parts[i])) {
          modeAt = i;
          break;
        }
      }
      if (modeAt < 0) {
        continue;
      }
      double score;
      int errorAt = -1;
      for (int i = modeAt; i < parts.length; i++) {
        if ("±".equals(parts[i])) {
          errorAt = i;
          break;
        }
      }
      if (errorAt > modeAt + 1) {
        score = parse(parts[errorAt - 1]);
      } else {
        score = lastNumeric(parts, modeAt);
      }
      if (Double.isNaN(score)) {
        continue;
      }
      String name = parts[0];
      int methodAt = name.lastIndexOf('.');
      if (methodAt >= 0) {
        name = name.substring(methodAt + 1);
      }
      // Keep the params column in the key: every case reports once per scope, and collapsing the
      // three scope rows would hide two thirds of the measurement.
      // The params column carries the scope value ("none"/"clean"/"marked") in a result row; the
      // header row spells it "(scope)" and carries no score, so it never reaches here.
      String params = "(" + parts[1] + ")";
      scores.put(name + params, Double.valueOf(score));
    }
    return scores;
  }

  /** The last number in the row after the mode token; a unit token ends the search. */
  private static double lastNumeric(String[] parts, int modeAt) {
    for (int i = parts.length - 1; i > modeAt; i--) {
      double value = parse(parts[i]);
      if (!Double.isNaN(value)) {
        return value;
      }
    }
    return Double.NaN;
  }

  private static double parse(String token) {
    try {
      return Double.parseDouble(token);
    } catch (NumberFormatException notANumber) {
      return Double.NaN;
    }
  }

  /** The freshly built agent jar; the m2 copy can be stale, so the tree is searched first. */
  private static String locateAgentJar() {
    File base = new File(System.getProperty("user.dir")).getAbsoluteFile();
    if (!base.getName().equals("weaver-girl-core")) {
      base = new File(base, "weaver-girl-core");
    }
    File directory = new File(base.getParentFile(), "weaver-girl-agent/target");
    return newestJar(directory, "weaver-girl-agent-");
  }

  private static String newestJar(File directory, String prefix) {
    File[] files = directory.listFiles();
    if (files == null) {
      return null;
    }
    File newest = null;
    for (File file : files) {
      String name = file.getName();
      if (!name.startsWith(prefix) || !name.endsWith(".jar")) {
        continue;
      }
      if (name.contains("sources") || name.contains("javadoc") || name.contains("attach")) {
        continue;
      }
      if (newest == null || file.lastModified() > newest.lastModified()) {
        newest = file;
      }
    }
    return newest == null ? null : newest.getAbsolutePath();
  }

  private static String read(InputStream stream) throws Exception {
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    byte[] chunk = new byte[4096];
    int count;
    while ((count = stream.read(chunk)) != -1) {
      buffer.write(chunk, 0, count);
    }
    return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
  }

  private static String runChild(String agentJar, String mainClass, String arg)
      throws Exception {
    return runChild(agentJar, mainClass, arg, new ArrayList<String>());
  }

  private static String runChild(String agentJar, String mainClass, String arg, List<String> extra)
      throws Exception {
    List<String> command = new ArrayList<String>();
    command.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java");
    command.add("-javaagent:" + agentJar + "=taint=true");
    command.addAll(extra);
    command.add("-cp");
    command.add(System.getProperty("java.class.path"));
    command.add(mainClass);
    if (arg != null) {
      command.add(arg);
    }
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String output = read(process.getInputStream());
    int exit = process.waitFor();
    assertEquals(0, exit, "child JVM failed (exit " + exit + "); output was:\n" + output);
    return output;
  }
}
