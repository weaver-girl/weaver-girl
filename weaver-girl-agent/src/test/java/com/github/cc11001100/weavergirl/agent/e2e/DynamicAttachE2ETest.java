package com.github.cc11001100.weavergirl.agent.e2e;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End-to-end dynamic attach: a real target JVM starts with <em>no</em> agent, the packaged agent
 * jar is attached to it at runtime through the JDK attach API, and the test asserts that (1) the
 * agent booted in dynamic mode, and (2) a second attach to the same JVM is ignored instead of
 * installing a second transformer.
 *
 * <p>This is the regression net for the {@code agentmain} path — {@link JavaAgentE2ETest} only
 * covers {@code premain}. It needs the packaged agent jar (run {@code mvn package -DskipTests}
 * first) and a JDK with the attach API; when the JDK cannot attach (e.g. a release that refuses
 * dynamic loading) it skips rather than fails.
 *
 * <p>The target is compiled here at runtime into a temp directory and launched with that
 * directory as its whole class path: under a surefire fork, {@code java.class.path} names the
 * surefire booter jar, not this module's test classes, so reusing it would launch a target that
 * cannot find its main class. Its output goes to a log file that the test polls, rather than a
 * pipe, so a failed run can print exactly what the target saw.
 */
class DynamicAttachE2ETest {

  private static final String TARGET_SOURCE =
      "public class AttachTargetApplication {\n"
          + "  public static void main(String[] args) throws Exception {\n"
          + "    System.out.println(\"TARGET_ALIVE on JDK \" + System.getProperty(\"java.version\"));\n"
          + "    System.out.flush();\n"
          // Long enough for two attaches plus the plugin scan a full agent bootstrap runs; the
          // test kills the process itself. A target that exits mid-attach makes the caller see
          // "Premature EOF".
          + "    Thread.sleep(180_000);\n"
          + "  }\n"
          + "}\n";

  @Test
  @Timeout(value = 180, unit = TimeUnit.SECONDS)
  void agentmainAttachesToALiveJvmAndRepeatedAttachIsIgnored() throws Exception {
    Path agentJar = findAgentJar();
    if (agentJar == null) {
      System.out.println("SKIP: Agent JAR not found. Run 'mvn package -DskipTests' first.");
      return;
    }
    Assumptions.assumeTrue(attachApiAvailable(), "JDK attach API unavailable");

    Path tempDir = Files.createTempDirectory("weaver-girl-attach-e2e");
    Path classes = Files.createDirectories(tempDir.resolve("classes"));
    Path log = tempDir.resolve("target.log");
    Process target = null;
    try {
      Path source = tempDir.resolve("AttachTargetApplication.java");
      Files.write(source, TARGET_SOURCE.getBytes(StandardCharsets.UTF_8));
      compile(source, classes);

      Path config = tempDir.resolve("weaver.yml");
      Files.write(config, "interceptors: []\n".getBytes(StandardCharsets.UTF_8));

      List<String> command = new ArrayList<>();
      command.add(getJavaExecutable());
      // Required (or merely warning-hidden) for dynamic loading on JDK 21+; a no-op earlier.
      command.add("-XX:+EnableDynamicAgentLoading");
      command.add("-cp");
      command.add(classes.toString());
      command.add("AttachTargetApplication");
      ProcessBuilder builder = new ProcessBuilder(command);
      builder.redirectErrorStream(true);
      builder.redirectOutput(log.toFile());
      target = builder.start();

      awaitLog(log, "TARGET_ALIVE", 20, TimeUnit.SECONDS);

      String args = "config=" + config;
      attach(agentJar, targetPid(target), args);
      awaitLog(log, "initialized with", 60, TimeUnit.SECONDS);

      // A repeated attach must be a no-op: the guard logs "already attached".
      attach(agentJar, targetPid(target), args);
      awaitLog(log, "already attached", 60, TimeUnit.SECONDS);

      String output = new String(Files.readAllBytes(log), StandardCharsets.UTF_8);
      assertEquals(
          1,
          countOccurrences(output, "WeaverGirl agent v"),
          "the agent must bootstrap exactly once across two attaches. Output:\n" + output);
      assertEquals(
          1,
          countOccurrences(output, "(dynamic attach)"),
          "the agent must boot in dynamic mode, not premain. Output:\n" + output);
    } catch (Throwable failure) {
      if (target != null) {
        System.err.println("E2E-DEBUG pid=" + targetPid(target) + " alive=" + target.isAlive());
      }
      if (Files.exists(log)) {
        System.err.println(
            "E2E-TARGET-OUTPUT >>>\n"
                + new String(Files.readAllBytes(log), StandardCharsets.UTF_8));
      }
      throw failure;
    } finally {
      if (target != null) {
        target.destroyForcibly();
        target.waitFor(10, TimeUnit.SECONDS);
      }
      deleteRecursively(tempDir.toFile());
    }
  }

  private static void compile(Path source, Path outputDir) {
    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    Assumptions.assumeTrue(compiler != null, "no system Java compiler (JDK required)");
    int exit =
        compiler.run(null, null, null, "-d", outputDir.toString(), source.toString());
    assertEquals(0, exit, "target compilation failed");
  }

  /** Poll the log file until it contains {@code needle}. */
  private static void awaitLog(Path log, String needle, long timeout, TimeUnit unit)
      throws Exception {
    long deadline = System.nanoTime() + unit.toNanos(timeout);
    while (System.nanoTime() < deadline) {
      if (Files.exists(log)
          && new String(Files.readAllBytes(log), StandardCharsets.UTF_8).contains(needle)) {
        return;
      }
      Thread.sleep(100);
    }
    fail("target log never contained '" + needle + "'");
  }

  private static int countOccurrences(String haystack, String needle) {
    int count = 0;
    int index = 0;
    while ((index = haystack.indexOf(needle, index)) >= 0) {
      count++;
      index += needle.length();
    }
    return count;
  }

  /**
   * The target's pid. {@code Process.pid()} is Java 9+, but this module compiles tests at release
   * 8, so it is read reflectively.
   */
  private static int targetPid(Process process) throws Exception {
    java.lang.reflect.Method pid = Process.class.getMethod("pid");
    return ((Number) pid.invoke(process)).intValue();
  }

  /**
   * Load the agent into {@code pid} through the JDK attach API.
   *
   * <p>{@code ByteBuddyAgent.attach} is not used: it first installs a helper agent into the
   * <em>test</em> JVM by self-attach, which JDK 21 refuses by default. {@code VirtualMachine} is
   * reached reflectively because the module compiles tests at release 8, where
   * {@code com.sun.tools.attach} is not on the compile path.
   */
  private static void attach(Path jar, int pid, String args) throws Exception {
    Class<?> vmClass = Class.forName("com.sun.tools.attach.VirtualMachine");
    Object vm = vmClass.getMethod("attach", String.class).invoke(null, Integer.toString(pid));
    try {
      vmClass
          .getMethod("loadAgent", String.class, String.class)
          .invoke(vm, jar.toFile().getAbsolutePath(), args);
    } finally {
      vmClass.getMethod("detach").invoke(vm);
    }
  }

  private static boolean attachApiAvailable() {
    try {
      Class.forName("com.sun.tools.attach.VirtualMachine");
      return true;
    } catch (Throwable noAttach) {
      return false;
    }
  }

  private static Path findAgentJar() {
    File dir = new File("target");
    if (!dir.exists()) dir = new File("weaver-girl-agent/target");
    if (!dir.exists()) dir = new File("../weaver-girl-agent/target");
    File[] jars =
        dir.listFiles(
            (d, name) ->
                name.startsWith("weaver-girl-agent-")
                    && name.endsWith(".jar")
                    && !name.contains("-sources")
                    && !name.contains("-javadoc")
                    && !name.contains("attach-cli"));
    return (jars != null && jars.length > 0) ? jars[0].toPath() : null;
  }

  private static void deleteRecursively(File file) {
    File[] children = file.listFiles();
    if (children != null) {
      for (File child : children) {
        deleteRecursively(child);
      }
    }
    file.delete();
  }

  private String getJavaExecutable() {
    return System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
  }
}
