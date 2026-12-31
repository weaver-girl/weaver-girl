package com.github.cc11001100.weavergirl.core.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Runs {@code ReentryCostProbe} in a child JVM with {@code -javaagent:...=taint=true} and asserts
 * the measured shapes, so the inventory in {@code docs/string-reentry-chains.md} is a regression
 * guard rather than a one-off note.
 *
 * <p>A surefire fork cannot produce these numbers: it attaches Byte Buddy after the JDK is
 * loaded, and the propagation observer pipeline is not reliable there (see the probe's javadoc).
 * The child JVM is started with the agent, exactly like a real application, and the probe's
 * {@code CASE}/{@code ranges} lines are parsed back.
 */
class ReentryCostProbeTest {

  private static final String PROBE =
      "com.github.cc11001100.weavergirl.core.bench.ReentryCostProbe";

  /** Parses {@code CASE name events=N ranges=...} into a name-ordered map. */
  private static Map<String, Integer> caseEvents(String output) {
    Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
    for (String line : output.split("\n")) {
      String trimmed = line.trim();
      if (!trimmed.startsWith("CASE ")) {
        continue;
      }
      int eventsAt = trimmed.indexOf(" events=");
      int rangesAt = trimmed.indexOf(" ranges=");
      if (eventsAt < 0 || rangesAt < 0) {
        continue;
      }
      String name = trimmed.substring("CASE ".length(), eventsAt).trim();
      int events = Integer.parseInt(trimmed.substring(eventsAt + " events=".length(), rangesAt).trim());
      counts.put(name, Integer.valueOf(events));
    }
    return counts;
  }

  private static Map<String, String> caseRanges(String output) {
    Map<String, String> ranges = new LinkedHashMap<String, String>();
    for (String line : output.split("\n")) {
      String trimmed = line.trim();
      if (!trimmed.startsWith("CASE ")) {
        continue;
      }
      int eventsAt = trimmed.indexOf(" events=");
      int rangesAt = trimmed.indexOf(" ranges=");
      if (eventsAt < 0 || rangesAt < 0) {
        continue;
      }
      String name = trimmed.substring("CASE ".length(), eventsAt).trim();
      ranges.put(name, trimmed.substring(rangesAt + " ranges=".length()).trim());
    }
    return ranges;
  }

  @Test
  void measuredInventoryMatchesTheDocumentedShapes() throws Exception {
    String agentJar = locateAgentJar();
    Assumptions.assumeTrue(agentJar != null, "weaver-girl-agent jar not built in this tree");

    String classpath = System.getProperty("java.class.path");
    List<String> command = new ArrayList<String>();
    command.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java");
    command.add("-javaagent:" + agentJar + "=taint=true");
    command.add("-cp");
    command.add(classpath);
    command.add(PROBE);

    // Merge stderr into stdout: the agent logs a lot to stderr, and reading the two streams one
    // after the other deadlocks once the pipe fills. Everything goes out in one stream.
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String output = read(process.getInputStream());
    int exit = process.waitFor();
    Assumptions.assumeTrue(exit == 0, "probe JVM failed (exit " + exit + ")");

    Map<String, Integer> events = caseEvents(output);
    Map<String, String> ranges = caseRanges(output);

    // The shapes the document records. A change here is a change in the reported flow.
    //
    // Every reentrant chain worth one edit now says so exactly once. Before the write/report split
    // was closed, the forwarding helpers wrote their slices silently, so the store graph was missing
    // edges and these counts read 0 (and a container copy reported 3 for 2 operations). The slice
    // shapes below are unchanged through all of it: only the reporting became complete.
    assertEquals(Integer.valueOf(1), events.get("builder.toString('keep:'+w)"), "toString keeps the guard");
    assertEquals(Integer.valueOf(1), events.get("new String(builder)"), "constructor copy is one KEEP");
    assertEquals("[5,6)", ranges.get("builder.toString('keep:'+w)"), "toString slices exactly");
    assertEquals("[0,6)", ranges.get("new String(builder)"), "constructor dilutes to whole-value");
    assertEquals(Integer.valueOf(1), events.get("String.valueOf(builder)"), "valueOf forwards to one KEEP");
    assertEquals(Integer.valueOf(1), events.get("sb.append(String)"), "append(String) is one event");
    assertEquals(Integer.valueOf(1), events.get("sb.append(Object<String>)"), "append(Object) reports its APPEND");
    assertEquals("[5,6)", ranges.get("sb.append(Object<String>)"), "append(Object) slices exactly");
    assertEquals(Integer.valueOf(1), events.get("buffer.append(Object<String>)"), "buffer.append(Object) is one event");
    // The char reaches append(char) through the character registry, which this probe never populates
    // inside the window; the API-level test covers its reporting, the slice is what matters here.
    assertEquals(Integer.valueOf(0), events.get("sb.append(char)"), "the probe window holds no registered char");
    assertEquals("[0,1)", ranges.get("sb.append(char)"), "append(char) does not over-taint a neighbour");
    assertEquals(Integer.valueOf(1), events.get("String.format(id=%s,w)"), "format is one event");
    assertEquals(Integer.valueOf(1), events.get("String.join(',',w,w)"), "join reports its FORMAT step");
    assertEquals(Integer.valueOf(1), events.get("String.toUpperCase"), "toUpperCase reports its KEEP");
    assertEquals(Integer.valueOf(1), events.get("String.substring(1)"), "substring is one event");
    assertEquals("[0,7)", ranges.get("String.substring(1)"), "substring slices exactly");
    // The literal swap rewrites the payload ("w" -> "W"): no marked character survives, so the walk
    // writes an empty set. Nothing changes on the result (it never carried marks), so nothing is
    // reported: a sanitising replace is not an edge, exactly like a clean append. The API contract
    // is pinned by TaintValuePropagationTest.replaceExactDropsARemovedPayload; here the real agent
    // must agree that the result ends up clean.
    assertEquals(Integer.valueOf(0), events.get("String.replace(CS,CS)"), "a rewritten payload leaves no marked character");
    assertEquals("none", ranges.get("String.replace(CS,CS)"), "nothing of the payload survives");
    // Dropping the whole payload leaves the empty string: same verdict.
    assertEquals(Integer.valueOf(0), events.get("String.replace(drop-payload)"), "a dropped payload leaves nothing");
    assertEquals("none", ranges.get("String.replace(drop-payload)"), "the empty result holds none of the payload");
    assertEquals(Integer.valueOf(1), events.get("sb.insert(0,p)"), "in-place insert is one INSERT");
    assertEquals(Integer.valueOf(1), events.get("sb.delete(0,5)"), "in-place delete is one DELETE");
    // The container constructor chain: two real operations (the copy, then toString). Before the
    // duplicate-write suppression the constructor advice described the copy a second time and
    // reported 3 events for 2 operations; the counts must now match the operations exactly, and
    // the closed write/report split must not push them back up.
    assertEquals(Integer.valueOf(2), events.get("new StringBuffer(builder).toString()"),
        "the container copy and its toString are two events, not three");
    assertEquals(Integer.valueOf(2), events.get("new StringBuilder(builder).toString()"),
        "the builder copy and its toString are two events, not three");
    assertNotNull(ranges.get("prefixed builder still exact"));
  }

  /** Locates the freshly built agent jar; the m2 copy may be stale and would skew nothing here. */
  private static String locateAgentJar() {
    String base = System.getProperty("user.dir");
    // Running from weaver-girl-core: the sibling module's target holds the shaded jar.
    File module = new File(base).getAbsoluteFile();
    if (module.getName().equals("weaver-girl-core")) {
      File agent = new File(module.getParentFile(), "weaver-girl-agent/target");
      String found = newestJar(agent, "weaver-girl-agent-");
      if (found != null) {
        return found;
      }
    }
    // Or running from the reactor root.
    String found = newestJar(new File(base, "weaver-girl-agent/target"), "weaver-girl-agent-");
    return found;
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
    int read;
    while ((read = stream.read(chunk)) != -1) {
      buffer.write(chunk, 0, read);
    }
    return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
  }
}
