package com.example.clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Test;

/**
 * Proves the finished jar works in the deployment shape a user actually has: the agent
 * distribution on disk, the plugin jar dropped into its {@code plugins/} directory, and a real JVM
 * started with {@code -javaagent}.
 *
 * <p>The harness test proves the callback; this one proves the packaging. {@code ServiceLoader}
 * reads the SPI file out of the jar, the agent's class loader isolates the plugin, the
 * {@code weavergirl-capabilities} marker decides whether the jar is loaded at all, and the hook fires
 * on the application's own class — none of which an in-process test can see.
 *
 * <p>Two runs, because they answer different questions:
 *
 * <ol>
 *   <li><b>Beside the built-in plugins.</b> The plugin jar is copied into the distribution's own
 *       {@code plugins/} directory, next to the 142 shipped jars. It has to be discovered without
 *       disturbing anything else.
 *   <li><b>Alone, through the marker.</b> A directory holding nothing but this jar, with {@code
 *       enabledPlugins=clock-plugin}. The loader must find exactly one plugin — which only holds if
 *       it read {@code META-INF/weavergirl-capabilities} from the jar.
 * </ol>
 *
 * <p>Both runs are skipped, not failed, when the agent distribution has not been built: this example
 * builds from released artifacts, so it cannot build the agent itself.
 *
 * <p>Neither run puts the example on the <em>application</em> class path. Were {@code target/classes}
 * used, it would carry {@code META-INF/services} and {@code ClockPlugin} itself, and the agent's
 * bootstrap would discover the plugin through the SPI path on its own loader — the jar's marker and
 * SPI file would never be read, and a broken jar would still pass. So each run gets a stripped
 * directory holding only {@code Clock} and {@code ClockDemo}: whatever the agent loads has to come
 * out of the jar, through the plugin class loader.
 */
class DistDiscoveryTest {

  /** The line the plugin writes per call; the hook firing is what makes it appear. */
  private static final String TICK_LABEL = "[clock-plugin] now() returned";

  /** The last "Loaded N plugins (..., ... out of M discovered)" line: the first is bootstrap. */
  private static final Pattern LOADED = Pattern.compile(
      "Loaded (\\d+) plugins \\((\\d+) succeeded, (\\d+) inactive, (\\d+) failed\\) out of (\\d+) discovered");

  @Test
  void pluginLoadsBesideTheShippedPlugins() throws Exception {
    Distribution distribution = Distribution.locate();

    File temp = distribution.unpackToTemp();
    File pluginDir = distribution.pluginDir(temp);
    File pluginJar = locateExampleJar();

    copy(pluginJar, new File(pluginDir, pluginJar.getName()));

    String output = distribution.run(temp, pluginDir, "clock-plugin,method-timing");
    Matcher summary = LOADED.matcher(lastLoadSummary(output));
    assertTrue(summary.find(), "no load summary in the output. Output:\n" + tail(output));
    assertEquals("0", summary.group(4), "no plugin fails. Summary: " + summary.group(0));
    // The directory holds 142 shipped jars plus this one, and the allowlist names two capabilities:
    // the selector reads each jar's marker and keeps exactly those two. A parser that dropped the
    // comma-separated tail would keep one; one that ignored markers would keep all 143.
    assertEquals("2", summary.group(5),
        "the allowlist keeps exactly the two named jars. Summary: " + summary.group(0));
    assertEquals("0", summary.group(3), "both named jars are active. Summary: " + summary.group(0));
    assertTrue(Integer.parseInt(summary.group(2)) >= 1,
        "at least the third-party plugin activates. Summary: " + summary.group(0));
    assertTrue(
        output.contains("Plugin clock-plugin loaded successfully"),
        "the agent did not load the third-party plugin. Output:\n" + tail(output));
    assertTickLines(output, 3);
  }

  @Test
  void markerSelectsThePluginWhenItIsTheOnlyJar() throws Exception {
    Distribution distribution = Distribution.locate();

    File temp = distribution.unpackToTemp();
    File lonely = new File(temp, "plugins-only-third-party");
    assertTrue(lonely.mkdirs() || lonely.isDirectory(), "cannot create " + lonely);
    File pluginJar = locateExampleJar();
    copy(pluginJar, new File(lonely, pluginJar.getName()));

    // enabledPlugins is an allowlist matched against the jar's capability marker. If the marker
    // were missing, the jar would be a drop-in and still load — but the shipped jars next to it are
    // not in this directory, so the count is what proves the marker was read.
    String output = distribution.run(temp, lonely, "clock-plugin");
    Matcher summary = LOADED.matcher(lastLoadSummary(output));
    assertTrue(summary.find(), "no load summary in the output. Output:\n" + tail(output));
    assertEquals("1", summary.group(2), "exactly one plugin activates. Summary: " + summary.group(0));
    assertEquals("0", summary.group(4), "no plugin fails. Summary: " + summary.group(0));
    assertEquals("1", summary.group(5), "exactly one plugin is discovered");

    assertTickLines(output, 3);
  }

  private static void assertTickLines(String output, int expected) {
    int count = 0;
    for (String line : output.split("\n")) {
      if (line.contains(TICK_LABEL)) {
        count++;
      }
    }
    assertEquals(expected, count, "the hook should write one line per call. Output:\n" + tail(output));
  }

  private static String lastLoadSummary(String output) {
    String last = "";
    Matcher matcher = LOADED.matcher(output);
    while (matcher.find()) {
      last = matcher.group();
    }
    return last;
  }

  /** The last forty lines, which is where the demo and its ticks are. */
  private static String tail(String output) {
    String[] lines = output.split("\n");
    int from = Math.max(0, lines.length - 40);
    StringBuilder builder = new StringBuilder();
    for (int i = from; i < lines.length; i++) {
      builder.append(lines[i]).append('\n');
    }
    return builder.toString();
  }

  private static File locateExampleJar() {
    File target = new File(TestPaths.basedir(), "target");
    File[] jars = target.listFiles(
        (dir, name) -> name.startsWith("weaver-girl-example-third-party-plugin")
            && name.endsWith(".jar")
            && !name.contains("-sources")
            && !name.contains("-javadoc"));
    assumeTrue(jars != null && jars.length > 0, "the example jar was not packaged — run verify");
    // The `plugin-jar-for-tests` execution runs before the test phase and carries the `pluginjar`
    // classifier, because the jar goal refuses to overwrite the project artifact. During `verify`
    // the plain jar from package is not there yet, so the classified one stands in for it — same
    // bytes, same marker, same SPI.
    File plain = null;
    File classified = null;
    for (File jar : jars) {
      if (jar.getName().contains("-pluginjar")) {
        classified = jar;
      } else {
        plain = jar;
      }
    }
    return plain != null ? plain : classified;
  }

  private static void copy(File from, File to) throws IOException {
    InputStream in = new FileInputStream(from);
    try {
      OutputStream out = new FileOutputStream(to);
      try {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
          out.write(buffer, 0, read);
        }
      } finally {
        out.close();
      }
    } finally {
      in.close();
    }
  }

  /** The unpacked agent distribution, found next to this example or in its own module. */
  private static final class Distribution {
    private final File zip;

    private Distribution(File zip) {
      this.zip = zip;
    }

    static Distribution locate() {
      List<File> candidates = new ArrayList<File>();
      File here = TestPaths.basedir();
      candidates.add(new File(here, "../../weaver-girl-agent/target"));
      candidates.add(new File(here, "../../../weaver-girl-agent/target"));

      for (File dir : candidates) {
        File[] zips = dir.listFiles(
            (d, name) -> name.startsWith("weaver-girl-agent-")
                && name.endsWith("-dist.zip"));
        if (zips != null && zips.length > 0) {
          Arrays.sort(zips);
          return new Distribution(zips[zips.length - 1]);
        }
      }
      assumeTrue(false, "no agent distribution in " + candidates
          + " — build it with ./mvnw -pl weaver-girl-agent -am package -DskipTests");
      return null;
    }

    File unpackToTemp() throws IOException {
      File temp = File.createTempFile("weaver-girl-third-party-", "");
      assertTrue(temp.delete(), "cannot clear " + temp);
      assertTrue(temp.mkdirs(), "cannot create " + temp);
      temp.deleteOnExit();
      ZipInputStream in = new ZipInputStream(new FileInputStream(zip));
      try {
        ZipEntry entry;
        while ((entry = in.getNextEntry()) != null) {
          File target = new File(temp, entry.getName());
          if (entry.isDirectory()) {
            target.mkdirs();
            continue;
          }
          File parent = target.getParentFile();
          if (parent != null) {
            parent.mkdirs();
          }
          FileOutputStream out = new FileOutputStream(target);
          try {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
              out.write(buffer, 0, read);
            }
          } finally {
            out.close();
          }
        }
      } finally {
        in.close();
      }
      return temp;
    }

    /** The distribution's own {@code plugins/} directory, wherever the assembly put it. */
    File pluginDir(File unpacked) {
      File plugins = find(unpacked, "plugins");
      assertTrue(plugins != null && plugins.isDirectory(),
          "the distribution has no plugins/ directory under " + unpacked);
      return plugins;
    }

    private File find(File dir, String name) {
      File[] children = dir.listFiles();
      if (children == null) {
        return null;
      }
      for (File child : children) {
        if (child.isDirectory() && child.getName().equals(name)) {
          return child;
        }
      }
      for (File child : children) {
        if (child.isDirectory()) {
          File found = find(child, name);
          if (found != null) {
            return found;
          }
        }
      }
      return null;
    }

    File agentJar(File unpacked) {
      File jar = findJar(unpacked);
      assertTrue(jar != null, "the distribution carries no agent jar under " + unpacked);
      return jar;
    }

    private File findJar(File dir) {
      File[] children = dir.listFiles();
      if (children == null) {
        return null;
      }
      for (File child : children) {
        if (child.isFile()
            && child.getName().startsWith("weaver-girl-agent-")
            && child.getName().endsWith(".jar")
            && !child.getName().contains("-sources")
            && !child.getName().contains("-javadoc")) {
          return child;
        }
      }
      for (File child : children) {
        if (child.isDirectory()) {
          File found = findJar(child);
          if (found != null) {
            return found;
          }
        }
      }
      return null;
    }

    /**
     * Start a real JVM with the agent, the plugin directory and a stripped copy of this example's
     * application classes.
     *
     * <p>The application class path holds {@code Clock} and {@code ClockDemo} only — never the plugin
     * jar, and never {@code target/classes} as a whole. A deployment never puts the plugin jar on the
     * application's class path, and {@code target/classes} would additionally carry {@code ClockPlugin}
     * and its {@code META-INF/services} entry, letting the agent's bootstrap discover the plugin
     * through its own loader and masking both a broken class loader and a broken jar marker.
     */
    String run(File unpacked, File pluginDir, String enabledPlugins)
        throws IOException, InterruptedException {
      File agentJar = agentJar(unpacked);
      File appClasses = appClassesOnly(TestPaths.basedir());

      List<String> command = new ArrayList<String>();
      command.add(javaExecutable());
      command.add("-javaagent:" + agentJar.getAbsolutePath()
          + "=plugins=" + pluginDir.getAbsolutePath()
          + ",enabledPlugins=" + enabledPlugins);
      command.add("-cp");
      command.add(appClasses.getAbsolutePath());
      command.add(ClockDemo.class.getName());

      ProcessBuilder builder = new ProcessBuilder(command);
      builder.redirectErrorStream(true);
      builder.directory(unpacked);
      Process process = builder.start();

      StringBuilder output = new StringBuilder();
      BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
      try {
        String line;
        while ((line = reader.readLine()) != null) {
          output.append(line).append('\n');
          if (output.length() > 4 * 1024 * 1024) {
            break;
          }
        }
      } finally {
        reader.close();
      }

      assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the demo did not finish within 60s");
      assertEquals(0, process.exitValue(), "the demo exited non-zero. Output:\n" + tail(output.toString()));
      assertTrue(output.toString().contains("ClockDemo: done"),
          "the demo did not reach its end. Output:\n" + tail(output.toString()));
      return output.toString();
    }

    /**
     * A directory holding only the application classes — {@code Clock} and {@code ClockDemo} — copied
     * fresh for each run.
     *
     * <p>Deliberately excludes {@code ClockPlugin} and {@code META-INF/services}: the agent finds
     * plugins either through SPI on its own loader or through the {@code plugins/} directory, and the
     * second path is the one this test exists to prove.
     */
    static File appClassesOnly(File basedir) throws IOException {
      File appDir = File.createTempFile("weaver-girl-app-classes-", "");
      assertTrue(appDir.delete(), "cannot clear " + appDir);
      assertTrue(appDir.mkdirs(), "cannot create " + appDir);
      appDir.deleteOnExit();
      File classes = new File(basedir, "target/classes/com/example/clock");
      File packageDir = new File(appDir, "com/example/clock");
      assertTrue(packageDir.mkdirs(), "cannot create " + packageDir);
      copy(new File(classes, "Clock.class"), new File(packageDir, "Clock.class"));
      copy(new File(classes, "ClockDemo.class"), new File(packageDir, "ClockDemo.class"));
      return appDir;
    }

    private static String javaExecutable() {
      String home = System.getProperty("java.home");
      File bin = new File(home, "bin");
      File java = new File(bin, "java");
      if (!java.isFile()) {
        java = new File(bin, "java.exe");
      }
      return java.getAbsolutePath();
    }
  }

  /** The module directory, wherever Maven started from. */
  private static final class TestPaths {

    static File basedir() {
      String named = System.getProperty("basedir");
      if (named != null && new File(named).isDirectory()) {
        return new File(named);
      }
      // Surefire runs in the module; a plain JUnit launcher may not.
      File here = new File("").getAbsoluteFile();
      while (here != null && !new File(here, "pom.xml").isFile()) {
        here = here.getParentFile();
      }
      assertTrue(here != null, "cannot find the example module directory");
      return here;
    }

    private TestPaths() {}
  }
}
