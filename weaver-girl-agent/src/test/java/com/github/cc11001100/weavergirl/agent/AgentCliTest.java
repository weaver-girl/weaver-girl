package com.github.cc11001100.weavergirl.agent;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import org.junit.jupiter.api.Test;

/**
 * The attach CLI is the operator's first contact with the agent. These tests pin the parts that
 * need no live JVM: usage, a missing pid, and the "this jar is not an agent" message that a
 * single-jar layout produces. They must never attach.
 */
class AgentCliTest {

  @Test
  void helpExitsZero() {
    assertEquals(0, capture(() -> AgentCli.run(new String[] {"help"}), false));
  }

  @Test
  void noArgumentsIsAUsageError() {
    assertEquals(1, capture(() -> AgentCli.run(new String[] {}), false));
  }

  @Test
  void attachWithoutPidIsAUsageError() {
    assertEquals(1, capture(() -> AgentCli.run(new String[] {"attach"}), false));
  }

  @Test
  void detachWithoutPortExplainsWhatToDo() {
    Captured capture = recorded(() -> AgentCli.run(new String[] {"detach", "1234"}));
    assertEquals(1, capture.exitCode);
    assertTrue(capture.err.contains("diagnosticsPort"), capture.err);
    assertTrue(capture.err.contains("one-way") || capture.err.contains("serves none"), capture.err);
  }

  @Test
  void unknownCommandPrintsUsage() {
    Captured capture = recorded(() -> AgentCli.run(new String[] {"frobnicate"}));
    assertEquals(1, capture.exitCode);
    assertTrue(capture.out.contains("attach-cli.jar"), capture.out);
  }

  @Test
  void attachingANonAgentJarNamesTheAgentJarItWants() throws Exception {
    // Point the CLI at a jar without Agent-Class in its manifest (must warn, not silently load).
    String cliJar = plainJar().getAbsolutePath();
    String previous = System.getProperty("weaver.agent.jar");
    System.setProperty("weaver.agent.jar", cliJar);
    try {
      Captured capture = recorded(() -> AgentCli.run(new String[] {"attach", "999999"}));
      assertEquals(2, capture.exitCode);
      assertTrue(capture.err.contains("no Agent-Class"), capture.err);
      assertTrue(capture.err.contains("-Dweaver.agent.jar"), capture.err);
    } finally {
      if (previous == null) {
        System.clearProperty("weaver.agent.jar");
      } else {
        System.setProperty("weaver.agent.jar", previous);
      }
    }
  }

  private static Captured recorded(IntAction action) {
    PrintStream originalOut = System.out;
    PrintStream originalErr = System.err;
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    try {
      System.setOut(new PrintStream(out));
      System.setErr(new PrintStream(err));
      return new Captured(action.run(), out.toString(), err.toString());
    } finally {
      System.setOut(originalOut);
      System.setErr(originalErr);
    }
  }

  private static int capture(IntAction action, boolean unused) {
    return recorded(action).exitCode;
  }

  /** A jar whose manifest declares no Agent-Class, so the CLI must refuse to load it. */
  private static java.io.File plainJar() throws Exception {
    java.io.File jar =
        java.nio.file.Files.createTempFile("not-an-agent", ".jar").toFile();
    jar.deleteOnExit();
    try (java.util.jar.JarOutputStream out =
        new java.util.jar.JarOutputStream(new java.io.FileOutputStream(jar))) {
      out.putNextEntry(new java.util.jar.JarEntry("placeholder.txt"));
      out.write("not an agent".getBytes(java.nio.charset.StandardCharsets.UTF_8));
      out.closeEntry();
    }
    return jar;
  }

  /** An action that reports the CLI exit code it produced. */
  private interface IntAction {
    int run();
  }

  private static final class Captured {
    final int exitCode;
    final String out;
    final String err;

    Captured(int exitCode, String out, String err) {
      this.exitCode = exitCode;
      this.out = out;
      this.err = err;
    }
  }
}
