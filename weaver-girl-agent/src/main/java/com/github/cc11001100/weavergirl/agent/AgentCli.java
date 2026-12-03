package com.github.cc11001100.weavergirl.agent;

import java.util.jar.JarFile;

/**
 * Operator CLI packaged as {@code attach-cli.jar}: {@code java -jar attach-cli.jar attach <pid>}.
 *
 * <p>Attaching used to require writing Java against the attach API — a real barrier for a shell
 * operator. A small jar in the distribution declares this class as its {@code Main-Class}, so the
 * common operations are one command away. The agent jar itself keeps no {@code Main-Class}.
 *
 * <p>The JDK attach API ({@code com.sun.tools.attach.VirtualMachine}) is reached reflectively: the
 * agent is packaged as Java 8 bytecode and has no compile-time dependency on a module that does
 * not exist on every JDK. Every reflective failure is reported as a plain-language line, never a
 * stack trace.
 *
 * <p>This is the only class the CLI touches. It must stay free of agent internals: {@code main()}
 * runs on the command-line JVM and must not load ByteBuddy or the engine there, or a
 * {@code -javaagent}-style load of the CLI's own jar would happen twice when the target is the
 * same class name. It only calls {@code VirtualMachine}, which loads the agent into the target.
 */
public final class AgentCli {

  private AgentCli() {}

  public static void main(String[] args) {
    System.exit(run(args));
  }

  /** Exit code: 0 success, 1 usage/attach failure, 2 unusable environment. */
  static int run(String[] args) {
    if (args.length == 0 || "help".equals(args[0]) || "-h".equals(args[0]) || "--help".equals(args[0])) {
      usage(System.out);
      return args.length == 0 ? 1 : 0;
    }
    String command = args[0];
    try {
      if ("attach".equals(command)) {
        return attach(args);
      }
      if ("detach".equals(command)) {
        return detach(args);
      }
      System.out.println("Unknown command: " + command);
      usage(System.out);
      return 1;
    } catch (CliException e) {
      System.err.println(e.getMessage());
      return e.exitCode;
    } catch (Throwable t) {
      // Attach failures surface after several reflection layers; report the root cause plainly.
      System.err.println("attach failed: " + describe(t));
      return 1;
    }
  }

  /** {@code attach <pid> [config=...] [diagnosticsPort=...]} */
  private static int attach(String[] args) throws Exception {
    if (args.length < 2) {
      throw new CliException("attach needs the target pid: agent.jar attach <pid> [k=v ...]", 1);
    }
    String pid = args[1];
    StringBuilder agentArgs = new StringBuilder();
    for (int i = 2; i < args.length; i++) {
      if (agentArgs.length() > 0) agentArgs.append(',');
      agentArgs.append(args[i]);
    }
    String jarPath = selfJar();
    load(pid, jarPath, agentArgs.toString());
    System.out.println("Attached weaver-girl agent (" + jarPath + ") to pid " + pid + ".");
    System.out.println(
        "Interception takes effect immediately on that JVM (already-loaded classes are retransformed).");
    return 0;
  }

  /** {@code detach <pid> [diagnosticsPort=...]} — a POST to the target's uninstall endpoint. */
  private static int detach(String[] args) throws Exception {
    if (args.length < 2) {
      throw new CliException("detach needs the target pid: agent.jar detach <pid> [diagnosticsPort=...]", 1);
    }
    int port = -1;
    for (int i = 2; i < args.length; i++) {
      String argument = args[i];
      if (argument.startsWith("diagnosticsPort=")) {
        try {
          port = Integer.parseInt(argument.substring("diagnosticsPort=".length()).trim());
        } catch (NumberFormatException notANumber) {
          throw new CliException("diagnosticsPort must be an integer: " + argument, 1);
        }
      }
    }
    if (port < 0) {
      throw new CliException(
          "detach needs diagnosticsPort=<port> (the HTTP port the agent serves on the target).\n"
              + "The agent you attached with the default config serves none; re-attach with "
              + "diagnosticsPort=9402 to enable detach.",
          1);
    }
    String response;
    try {
      response = postUninstall(port);
    } catch (CliException e) {
      throw e;
    } catch (Throwable t) {
      throw new CliException(
          "Could not reach the agent on localhost:" + port + " (" + describe(t) + ").\n"
              + "The agent must have been started/attached with diagnosticsPort=" + port
              + ", and detach is one-way: the endpoint disappears afterwards.",
          1);
    }
    System.out.println("Detach requested: " + response);
    System.out.println("The agent has been unweaved and shut down on that JVM; the process itself stays up.");
    return 0;
  }

  /** POST /agent/uninstall and return the response body. */
  private static String postUninstall(int port) throws Exception {
    java.net.HttpURLConnection connection =
        (java.net.HttpURLConnection)
            new java.net.URL("http://127.0.0.1:" + port + "/agent/uninstall").openConnection();
    connection.setRequestMethod("POST");
    connection.setConnectTimeout(3000);
    connection.setReadTimeout(3000);
    connection.setDoOutput(true);
    connection.getOutputStream().close();
    int status = connection.getResponseCode();
    java.io.InputStream in =
        status >= 400 ? connection.getErrorStream() : connection.getInputStream();
    String body = in == null ? "" : readFully(in);
    if (status == 404) {
      throw new CliException(
          "The agent on that port has no /agent/uninstall endpoint (404). It is an older build "
              + "than this CLI; re-attach with this release's agent jar before detaching.",
          1);
    }
    if (status != 202) {
      throw new CliException("uninstall endpoint answered " + status + ": " + body, 1);
    }
    return body;
  }

  private static String readFully(java.io.InputStream in) throws java.io.IOException {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    byte[] buffer = new byte[1024];
    int n;
    while ((n = in.read(buffer)) != -1) {
      out.write(buffer, 0, n);
    }
    return new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
  }

  /**
   * "The jar is the agent" strictly conflicts with "the jar is also the CLI", so there are two:
   * this one is {@code dist/weaver-girl-agent.jar} (Premain-Class/Agent-Class, no Main-Class); the
   * Main-Class jar is {@code dist/attach-cli.jar}. This method throws a targeted message when the
   * operator pointed the CLI jar at itself.
   */
  private static void assertAgentJar(String jarPath) {
    try (JarFile jar = new JarFile(jarPath)) {
      if (jar.getManifest() == null
          || jar.getManifest().getMainAttributes().getValue("Agent-Class") == null) {
        throw new CliException(
            jarPath
                + " has no Agent-Class, so it cannot be loaded as an agent.\n"
                + "Expected the distribution layout: attach-cli.jar and weaver-girl-agent.jar side "
                + "by side.\n"
                + "From a single jar, point at the agent explicitly with "
                + "-Dweaver.agent.jar=/path/to/weaver-girl-agent.jar",
            2);
      }
    } catch (java.io.IOException cannotRead) {
      throw new CliException("Cannot read " + jarPath + ": " + cannotRead.getMessage(), 2);
    }
  }

  /**
   * Load {@code agentJar} into {@code pid}. The manifest check runs first so pointing the CLI at
   * a non-agent jar fails with a readable message instead of the JVM's own complaint.
   */
  private static void load(String pid, String agentJar, String agentArgs) throws Exception {
    assertAgentJar(agentJar);
    Class<?> vmClass = Class.forName("com.sun.tools.attach.VirtualMachine");
    Object vm;
    try {
      vm = vmClass.getMethod("attach", String.class).invoke(null, pid);
    } catch (Throwable noTarget) {
      throw new CliException(
          "No such JVM at pid " + pid + " (" + describe(noTarget) + "). Run 'jps -l' to list pids.",
          1);
    }
    try {
      if (agentArgs.isEmpty()) {
        vmClass.getMethod("loadAgent", String.class).invoke(vm, agentJar);
      } else {
        vmClass
            .getMethod("loadAgent", String.class, String.class)
            .invoke(vm, agentJar, agentArgs);
      }
    } finally {
      vmClass.getMethod("detach").invoke(vm);
    }
  }

  /**
   * The agent jar to load: {@code -Dweaver.agent.jar=...}, else the jar this CLI lives in when it
   * is a standalone attach-cli.jar, else the agent jar beside it.
   */
  private static String selfJar() {
    String explicit = System.getProperty("weaver.agent.jar");
    if (explicit != null && !explicit.isEmpty()) {
      return new java.io.File(explicit).getAbsolutePath();
    }
    try {
      java.security.CodeSource source = AgentCli.class.getProtectionDomain().getCodeSource();
      java.net.URL location = source == null ? null : source.getLocation();
      if (location != null && "file".equals(location.getProtocol())) {
        java.io.File file = new java.io.File(location.toURI());
        // The distribution layout: attach-cli.jar beside the agent jar. The jar is versioned on
        // disk (weaver-girl-agent-<version>.jar), so accept that shape as well as the plain name.
        java.io.File sibling = findAgentJarBeside(file.getParentFile());
        if (sibling != null) {
          return sibling.getAbsolutePath();
        }
        // Single-jar layout: this jar may be the agent jar itself (it carries Agent-Class).
        if (carriesAgentClass(file)) {
          return file.getAbsolutePath();
        }
      }
    } catch (Exception ignored) {
      // Fall through to the warning below.
    }
    throw new CliException(
        "Cannot tell which agent jar to load. Pass -Dweaver.agent.jar=/path/to/weaver-girl-agent.jar",
        2);
  }

  /** The agent jar beside the CLI: {@code weaver-girl-agent.jar} or {@code weaver-girl-agent-*.jar}. */
  private static java.io.File findAgentJarBeside(java.io.File directory) {
    java.io.File plain = new java.io.File(directory, "weaver-girl-agent.jar");
    if (plain.isFile()) {
      return plain;
    }
    java.io.File[] candidates =
        directory.listFiles(
            (dir, name) ->
                name.startsWith("weaver-girl-agent-")
                    && name.endsWith(".jar")
                    && !name.contains("attach-cli")
                    && !name.contains("-sources")
                    && !name.contains("-javadoc")
                    && !name.contains("-tests"));
    if (candidates == null || candidates.length == 0) {
      return null;
    }
    java.util.Arrays.sort(candidates);
    return candidates[0];
  }

  /** Whether {@code file} is an agent jar (declares Agent-Class), so it can be loaded. */
  private static boolean carriesAgentClass(java.io.File file) {
    try (JarFile jar = new JarFile(file)) {
      return jar.getManifest() != null
          && jar.getManifest().getMainAttributes().getValue("Agent-Class") != null;
    } catch (java.io.IOException notAJar) {
      return false;
    }
  }

  private static String describe(Throwable failure) {
    Throwable root = failure;
    while (root.getCause() != null && root.getCause() != root) {
      root = root.getCause();
    }
    String message = root.getMessage();
    return root.getClass().getSimpleName() + (message == null ? "" : ": " + message);
  }

  private static void usage(java.io.PrintStream out) {
    out.println("Weaver-Girl attach CLI");
    out.println();
    out.println("  java -jar attach-cli.jar attach <pid> [key=value ...]");
    out.println("      Load the agent into a running JVM (dynamic attach).");
    out.println("      Example: attach 1234 diagnosticsPort=9402");
    out.println();
    out.println("  java -jar attach-cli.jar detach <pid> diagnosticsPort=<port>");
    out.println("      Unweave and shut the agent down; the process keeps running.");
    out.println();
    out.println("  java -jar attach-cli.jar help");
    out.println();
    out.println("For startup-time instrumentation use -javaagent:weaver-girl-agent.jar instead.");
  }

  /** A CLI failure with a chosen exit code and an operator-facing message. */
  private static final class CliException extends RuntimeException {
    final int exitCode;

    CliException(String message, int exitCode) {
      super(message);
      this.exitCode = exitCode;
    }
  }
}
