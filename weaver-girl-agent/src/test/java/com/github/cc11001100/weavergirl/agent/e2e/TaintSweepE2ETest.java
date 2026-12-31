package com.github.cc11001100.weavergirl.agent.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Test for the taint retransform sweep in {@code TaintInstrumentation.instrumentJdk}.
 *
 * <p>Runs a separate JVM under the real {@code -javaagent} jar with the taint plugin. The matrix
 * covers the classes the second {@code AgentBuilder} weaves that the JVM already defined at
 * startup ({@code IntPipeline}, {@code ByteArrayInputStream}, {@code GZIPInputStream}): a class
 * defined before the builder installs is never seen by its lazy matchers, so the sweep is what
 * makes the advice run at all.
 *
 * <p>Skipped when the agent jar is not built (run {@code mvn package}) or a compiler is
 * unavailable, so a build without the distribution artifacts still reports honestly.
 */
class TaintSweepE2ETest {

  /** What each case must say once the sweep reaches the class the JVM already defined. */
  private static final Map<String, Boolean> EXPECTED = new LinkedHashMap<>();

  static {
    EXPECTED.put("codepoints-toarray", true);
    EXPECTED.put("codepoints-ctor", true);
    EXPECTED.put("chars-toarray", true);
    EXPECTED.put("bais-read", true);
    EXPECTED.put("bais-read-array", true);
    EXPECTED.put("gzip-readback", true);
  }

  @Test
  void alreadyDefinedClassesAreWovenAfterTheAgentInstalls() throws Exception {
    Path agentJar = findAgentJar();
    Assumptions.assumeTrue(agentJar != null, "agent jar not built (run mvn package first)");
    Path plugins = findPluginDirectory(agentJar);
    Assumptions.assumeTrue(
        plugins != null, "target/plugins with the taint plugin not built");
    Assumptions.assumeTrue(
        ToolProvider.getSystemJavaCompiler() != null, "no compiler available to build the probe");

    Path work = Files.createTempDirectory("weaver-taint-sweep");
    Path classes = work.resolve("classes");
    Files.createDirectories(classes);
    Path source = work.resolve("TaintSweepProbe.java");
    Files.copy(
        TaintSweepE2ETest.class.getResourceAsStream("/taint-sweep/TaintSweepProbe.java"), source);

    int compiled =
        ToolProvider.getSystemJavaCompiler()
            .run(
                null,
                null,
                null,
                "-cp",
                apiClasspath(),
                "-d",
                classes.toString(),
                source.toString());
    assertEquals(0, compiled, "the probe must compile against the api jar");

    List<String> command = new ArrayList<>();
    command.add(javaExecutable());
    command.add("-Xbootclasspath/a:" + apiJar().toAbsolutePath());
    command.add(
        "-javaagent:"
            + agentJar.toAbsolutePath()
            + "=plugins="
            + plugins.toAbsolutePath()
            + ",taint=true");
    command.add("-cp");
    command.add(classes + File.pathSeparator + apiJar().toAbsolutePath());
    command.add("TaintSweepProbe");

    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    StringBuilder output = new StringBuilder();
    try (BufferedReader reader =
        new BufferedReader(
            new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        output.append(line).append('\n');
      }
    }
    assertTrue(
        process.waitFor(180, TimeUnit.SECONDS),
        "the probe must finish within three minutes; output so far:\n" + output);
    assertEquals(0, process.exitValue(), "the probe must exit cleanly. Output:\n" + output);

    Map<String, Boolean> observed = parse(output.toString());
    List<String> missing = new ArrayList<>();
    for (String id : EXPECTED.keySet()) {
      if (observed.containsKey(id) == false) {
        missing.add(id);
      }
    }
    assertTrue(
        missing.isEmpty(),
        "the probe stopped reporting cases "
            + missing
            + " — an attach or parse failure, not a taint result. Output:\n"
            + output);

    List<String> wrong = new ArrayList<>();
    for (Map.Entry<String, Boolean> entry : EXPECTED.entrySet()) {
      Boolean actual = observed.get(entry.getKey());
      if (entry.getValue().equals(actual) == false) {
        wrong.add(
            entry.getKey()
                + " expected "
                + (entry.getValue() ? "TAINTED" : "CLEAN")
                + " but was "
                + (actual ? "TAINTED" : "CLEAN"));
      }
    }
    assertTrue(
        wrong.isEmpty(),
        "classes defined before the advice was installed did not get it:\n  "
            + String.join("\n  ", wrong)
            + "\nThe second AgentBuilder's types are listed in "
            + "TaintInstrumentation.SECOND_BUILDER_TYPES; every type added there must be "
            + "retransformed explicitly, or this matrix goes red.\nfull matrix: "
            + observed
            + "\n--- probe output ---\n"
            + output);
  }

  private static Map<String, Boolean> parse(String output) {
    Map<String, Boolean> cases = new LinkedHashMap<>();
    for (String line : output.split("\n")) {
      String[] parts = line.trim().split(" ");
      if (parts.length < 3 || "CASE".equals(parts[0]) == false) {
        continue;
      }
      if ("TAINTED".equals(parts[2])) {
        cases.put(parts[1], true);
      } else if ("CLEAN".equals(parts[2])) {
        cases.put(parts[1], false);
      }
    }
    return cases;
  }

  private static Path findAgentJar() {
    File dir = new File(System.getProperty("user.dir"));
    if (dir.getName().equals("weaver-girl-agent") == false) {
      dir = dir.toPath().resolve("weaver-girl-agent").toFile();
    }
    File target = dir.toPath().resolve("target").toFile();
    if (target.isDirectory() == false) {
      return null;
    }
    File[] jars =
        target.listFiles(
            (d, name) ->
                name.startsWith("weaver-girl-agent-")
                    && name.endsWith(".jar")
                    && name.contains("-sources") == false
                    && name.contains("-javadoc") == false
                    && name.contains("attach-cli") == false
                    && name.startsWith("original-") == false);
    return jars == null || jars.length == 0 ? null : jars[0].toPath();
  }

  private static Path findPluginDirectory(Path agentJar) {
    Path plugins = agentJar.getParent().resolve("plugins");
    if (Files.isDirectory(plugins) == false) {
      return null;
    }
    try {
      boolean taintPresent =
          Files.list(plugins)
              .anyMatch(p -> p.getFileName().toString().startsWith("weaver-girl-runtime-taint"));
      return taintPresent ? plugins : null;
    } catch (Exception unavailable) {
      return null;
    }
  }

  /** The api jar sits next to the agent jar in the local repository, or in the reactor. */
  private static Path apiJar() {
    File apiTarget =
        new File(System.getProperty("user.dir"), "weaver-girl-api/target").getAbsoluteFile();
    File repoApi =
        new File(
            System.getProperty("user.home")
                + "/.m2/repository/io/github/cc11001100/weaver-girl-api/1.1.0/weaver-girl-api-1.1.0.jar");
    if (repoApi.isFile()) {
      return repoApi.toPath();
    }
    File[] jars =
        apiTarget.listFiles((d, n) -> n.startsWith("weaver-girl-api-") && n.endsWith(".jar"));
    if (jars != null && jars.length > 0) {
      return jars[0].toPath();
    }
    throw new IllegalStateException("weaver-girl-api jar not found (run mvn package)");
  }

  private static String apiClasspath() {
    return apiJar().toAbsolutePath().toString();
  }

  private static String javaExecutable() {
    return System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
  }
}
