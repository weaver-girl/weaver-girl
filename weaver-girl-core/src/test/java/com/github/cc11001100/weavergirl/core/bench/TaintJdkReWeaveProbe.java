package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.core.taint.TaintInstrumentation;
import com.github.cc11001100.weavergirl.weave.SelfTransformer;
import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.List;
import net.bytebuddy.agent.ByteBuddyAgent;

/**
 * Does an application reload re-weave the JDK classes the taint runtime already instrumented?
 *
 * <p>The 2026-12-16 JMH round measured {@code String.substring} at ~40 ns/call with the agent and
 * ~1 ns without, found {@code String::substring (163 bytes)} permanently at C1, and attributed it to
 * the JDK taint weaving being re-run by plugin loads. That attribution was not checked directly.
 * This probe checks it with the JVM's own compilation log:
 *
 * <ol>
 *   <li>install the taint runtime ({@code TaintInstrumentation.install});
 *   <li>warm {@code String.substring} for a while (it reaches C2);
 *   <li>simulate an application reload exactly the way the engine does it — a
 *       {@code retransformClasses} pass over the classes the new definitions match;
 *   <li>read {@code -XX:+PrintCompilation} and count {@code String::substring} invalidations
 *       ({@code made not entrant}) after the retransform.
 * </ol>
 *
 * <p>The retransform target list is the question under test: which loaded classes does the agent
 * re-submit on a reload, and can {@code java.lang.String} end up in it? Run:
 *
 * <pre>
 *   java -XX:+EnableDynamicAgentLoading -XX:+PrintCompilation -cp &lt;classpath&gt; \
 *     -Dwg.printCompilation=/tmp/pc.log <br>
 *     com.github.cc11001100.weavergirl.core.bench.TaintJdkReWeaveProbe
 * </pre>
 *
 * <p>Two modes:
 *
 * <ul>
 *   <li>{@code selectOnly} — print the classification the engine's reload pass would apply to
 *       {@code java.lang.String} and to a JDK class the engine does rewrite (a control);
 *   <li>{@code retransformString} — actually retransform {@code java.lang.String} and report the
 *       invalidations, which is what the reload path must never do.
 * </ul>
 */
public final class TaintJdkReWeaveProbe {

  private static final int WARMUP_MILLIS = Integer.getInteger("warmupMs", 4000);

  private TaintJdkReWeaveProbe() {}

  public static void main(String[] args) throws Exception {
    Instrumentation instrumentation = ByteBuddyAgent.install();
    TaintInstrumentation.install(instrumentation);
    System.out.println("taintInstall ok=" + TaintInstrumentation.isJdkInstrumented()
        + " failure=" + TaintInstrumentation.installFailure());

    // Warm substring so it is compiled before anything else happens.
    long checksum = 0;
    long end = System.currentTimeMillis() + WARMUP_MILLIS;
    while (System.currentTimeMillis() < end) {
      for (int i = 0; i < 50_000; i++) {
        checksum += "weaver-girl-warmup-string".substring(0, 4).length();
      }
    }
    System.out.println("warmup done, checksum=" + checksum);

    // The engine's own screenshot of a reload pass: the classes it would submit.
    int loaded = 0;
    int wouldSubmit = 0;
    List<String> submittedJdk = new ArrayList<String>();
    for (Class<?> clazz : instrumentation.getAllLoadedClasses()) {
      loaded++;
      if (clazz.isArray() || clazz.isPrimitive() || !instrumentation.isModifiableClass(clazz)) {
        continue;
      }
      String name = clazz.getName();
      boolean neverRewritten = SelfTransformer.mustNotRewrite(name.replace('.', '/'));
      if (neverRewritten) {
        // This is the engine path's screen. If it holds for String, the reload pass cannot
        // re-weave it and the round-28 attribution is wrong for the engine path.
        continue;
      }
      wouldSubmit++;
      if (name.startsWith("java.")) {
        submittedJdk.add(name);
      }
    }
    System.out.println("mode=selectOnly loaded=" + loaded + " wouldSubmit=" + wouldSubmit
        + " jdkWouldSubmit=" + submittedJdk.size() + " sample="
        + (submittedJdk.size() > 6 ? submittedJdk.subList(0, 6) : submittedJdk));
    System.out.println("mustNotRewrite(java/lang/String)="
        + SelfTransformer.mustNotRewrite("java/lang/String")
        + " mustNotRewrite(java/lang/StringBuilder)="
        + SelfTransformer.mustNotRewrite("java/lang/StringBuilder")
        + " mustNotRewrite(com/example/App)=" + SelfTransformer.mustNotRewrite("com/example/App"));

    if (Boolean.getBoolean("retransformString")) {
      // Negative control: a retransform of an already-woven String invalidates its compiled code.
      // Whatever the reload path is, this must never be the way a plugin load reaches String.
      long before = System.currentTimeMillis();
      instrumentation.retransformClasses(String.class);
      System.out.println("retransformed java.lang.String at uptime+" + (System.currentTimeMillis() - before)
          + "ms; check the PrintCompilation log for 'String::substring ... made not entrant'");
    }
    System.out.println("PROBE DONE");
  }
}
