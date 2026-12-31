package com.github.cc11001100.weavergirl.core.taint;

import static net.bytebuddy.matcher.ElementMatchers.named;

import com.github.cc11001100.weavergirl.api.taint.TaintBridge;
import java.lang.instrument.Instrumentation;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.matcher.ElementMatchers;

/**
 * Installs taint advice on {@code String}, {@code StringBuilder}, {@code ProcessBuilder}, and
 * {@code Runtime}, and registers {@link TaintConcatTransformer} for Java 9+ {@code invokedynamic}
 * concatenation. The bridge classes are appended to the bootstrap loader first so advice inlined
 * into JDK methods and rewritten application call sites resolve the same {@link TaintBridge} the
 * application hooks use.
 */
public final class TaintInstrumentation {

  private TaintInstrumentation() {}

  // The bootstrap (bridge jar + status flags) lives in TaintBridgeBootstrap; these are the same-name
  // delegates the rest of the agent and its tests call.

  public static boolean isJdkInstrumented() {
    return TaintBridgeBootstrap.isJdkInstrumented();
  }

  /** Whether Java 9+ {@code invokedynamic} concatenation was hooked. */
  public static boolean isConcatInstrumented() {
    return TaintBridgeBootstrap.isConcatInstrumented();
  }

  /** Whether the JDK executor task wrapping (taint across thread pools) was installed. */
  public static boolean isExecutorInstrumented() {
    return TaintBridgeBootstrap.isExecutorInstrumented();
  }

  public static Throwable installFailure() {
    return TaintBridgeBootstrap.installFailure();
  }

  /**
   * Re-condition the woven JDK methods for request traffic, once startup is done.
   *
   * <p>The taint install warms the helpers at its own end, but plugin scanning continues afterwards
   * and every {@code String}/{@code StringBuilder} call it makes has no scope open. HotSpot folds
   * the {@code ArrayDeque.isEmpty} that the advice inlines into those JDK methods to "always
   * true", and the first request with a scope flips it — measured with {@code -XX:+LogCompilation}
   * as {@code unstable_if} on {@code java.util.ArrayDeque isEmpty}, inlined under
   * {@code TaintBridge.hasAnyMark} and {@code String.substring}. Calling this once after the whole
   * plugin load makes the warm-up the last observation the compiler takes before a request arrives.
   *
   * <p>A no-op when taint was never installed; cheap (one warm-up pass) otherwise.
   */
  public static void warmForTraffic() {
    if (TaintBridgeBootstrap.isJdkInstrumented()) {
      TaintBridgeBootstrap.warmForTraffic();
    }
  }

  public static void install(Instrumentation instrumentation) {
    TaintBridgeBootstrap.install(instrumentation, () -> instrumentJdk(instrumentation));
  }

  private static void instrumentJdk(Instrumentation instrumentation) {
    AgentBuilder builder =
        new AgentBuilder.Default()
            .ignore(ElementMatchers.nameStartsWith("net.bytebuddy."))
            .disableClassFormatChanges()
            .with(new AgentBuilder.InjectionStrategy.UsingInstrumentation(
                instrumentation, new java.io.File(System.getProperty("java.io.tmpdir"))))
            .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
            .with(AgentBuilder.InitializationStrategy.NoOp.INSTANCE)
            .with(AgentBuilder.TypeStrategy.Default.REDEFINE);

    builder =
        builder
            .type(named("java.lang.String"))
            .transform(new TaintTransformers.StringTransformer())
            .type(named("java.lang.StringBuilder"))
            .transform(new TaintTransformers.StringBuilderTransformer())
            .type(named("java.lang.StringBuffer"))
            .transform(new TaintTransformers.StringBuilderTransformer())
            .type(named("java.util.Arrays"))
            .transform(new TaintTransformers.ArraysTransformer())
            // The regex replace hop every JVM language delegates to (Scala Regex, Kotlin's
            // Regex.replace, Java's Pattern.matcher(x).replaceAll). String.replaceAll was covered;
            // the Matcher form was not, so a value scrubbed there reached the sink clean.
            .type(named("java.util.regex.Pattern"))
            .transform(new TaintTransformers.PatternTransformer())
            .type(named("java.util.regex.Matcher"))
            .transform(new TaintTransformers.MatcherTransformer())
            .type(named("java.lang.ProcessBuilder"))
            .transform(new TaintTransformers.ProcessBuilderTransformer())
            .type(named("java.lang.Runtime"))
            .transform(new TaintTransformers.RuntimeTransformer())
            // Decoding re-exposes attacker data: the decoded text inherits the input's source as a
            // whole value (the alphabet mapping has no character window to rebuild).
            .type(named("java.util.Base64$Encoder"))
            .transform(new TaintTransformers.Base64Transformer())
            .type(named("java.util.Base64$Decoder"))
            .transform(new TaintTransformers.Base64Transformer())
            .type(named("java.net.URLDecoder"))
            .transform(new TaintTransformers.UrlDecoderTransformer())
            // Executor submissions carry the submitting thread's scopes into the worker, which is
            // where request-scoped taint normally stops without a plugin.
            .type(named("java.util.concurrent.ThreadPoolExecutor"))
            .transform(new TaintTransformers.ExecutorTransformer())
            .type(named("java.util.concurrent.ForkJoinPool"))
            .transform(new TaintTransformers.ExecutorTransformer())
            // ScheduledThreadPoolExecutor overrides execute() and queues the task itself, so its
            // schedule() overloads are the only point where the submitting scope can be captured.
            // Only the one-shot schedule() overloads are hooked: wrapping a periodic task would
            // pin the scheduling request's scope for the lifetime of the process.
            .type(named("java.util.concurrent.ScheduledThreadPoolExecutor"))
            .transform(new TaintTransformers.ScheduledExecutorTransformer())
            // A raw Thread carries nothing by default: the task is bound in its constructor, and
            // the executor advice never sees it. Wrap the task there, so new Thread(taintedTask)
            // behaves like an executor submission.
            .type(named("java.lang.Thread"))
            .transform(new TaintTransformers.ThreadTransformer());

    builder.installOn(instrumentation);

    // The boxed primitives' parsers/renderers, and String.codePoints()'s primitive stream. A
    // registry keyed on the value keeps a parsed primitive's origin; the stream carries the
    // receiver's marks so toArray() can stamp the int[] it builds. A separate builder so a
    // platform refusal of these classes cannot affect the string wiring above.
    try {
      new AgentBuilder.Default()
          .ignore(ElementMatchers.nameStartsWith("net.bytebuddy."))
          .disableClassFormatChanges()
          .with(new AgentBuilder.InjectionStrategy.UsingInstrumentation(
              instrumentation, new java.io.File(System.getProperty("java.io.tmpdir"))))
          .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
          .with(AgentBuilder.InitializationStrategy.NoOp.INSTANCE)
          .with(AgentBuilder.TypeStrategy.Default.REDEFINE)
          .type(named("java.util.stream.IntPipeline"))
          .transform(new TaintTransformers.IntPipelineTransformer())
          // A reference stream built over attacker text (String.lines()/splitAsStream()): its
          // terminals produce elements that are windows of the receiver, so the terminal's result
          // is stamped from the stream link.
          .type(named("java.util.stream.ReferencePipeline"))
          .transform(new TaintTransformers.ReferenceStreamTransformer())
          .type(named("java.lang.Integer"))
          .transform(new TaintTransformers.NumberTransformer())
          .type(named("java.lang.Long"))
          .transform(new TaintTransformers.NumberTransformer())
          .type(named("java.lang.Short"))
          .transform(new TaintTransformers.NumberTransformer())
          .type(named("java.lang.Byte"))
          .transform(new TaintTransformers.NumberTransformer())
          .type(named("java.lang.Double"))
          .transform(new TaintTransformers.NumberTransformer())
          .type(named("java.lang.Float"))
          .transform(new TaintTransformers.NumberTransformer())
          .type(named("java.lang.Character"))
          .transform(new TaintTransformers.NumberTransformer())
          // The byte-stream plumbing a compressed/stored payload travels through: the deflater
          // writes its compressed bytes to whatever stream it wraps, and an inflater reads the
          // compressed array back.
          .type(named("java.io.ByteArrayOutputStream"))
          .transform(new TaintTransformers.StreamTransformer())
          .type(named("java.io.ByteArrayInputStream"))
          .transform(new TaintTransformers.StreamTransformer())
          .type(named("java.util.zip.GZIPInputStream"))
          .transform(new TaintTransformers.FilterStreamTransformer())
          // The output (deflating) streams are NOT woven: GZIPOutputStream's constructor runs
          // Deflater.init, a native intrinsic; rewriting that constructor makes the JIT miscompile
          // it and the JVM takes a SIGSEGV (docs/taint-problems/09, reproduced). The decompressed
          // side is the one that re-exposes attacker text anyway.
          .type(named("java.util.zip.InflaterInputStream"))
          .transform(new TaintTransformers.FilterStreamTransformer())
          .type(named("java.util.zip.ZipInputStream"))
          .transform(new TaintTransformers.FilterStreamTransformer())
          .type(named("java.util.zip.ZipOutputStream"))
          .transform(new TaintTransformers.FilterStreamTransformer())
          // Buffered / piped streams: an application copies a value through one of these, and a
          // read from it hands the bytes back. BufferedInputStream is the common one a case
          // reaches by {@code read(byte[])}; the constructor link lets the read resolve the
          // wrapped stream's marks.
          .type(named("java.io.BufferedInputStream"))
          .transform(new TaintTransformers.FilterStreamTransformer())
          .type(named("java.io.BufferedOutputStream"))
          .transform(new TaintTransformers.FilterStreamTransformer())
          .type(named("java.io.PipedInputStream"))
          .transform(new TaintTransformers.FilterStreamTransformer())
          .type(named("java.io.PipedOutputStream"))
          .transform(new TaintTransformers.FilterStreamTransformer())
          .type(named("java.io.FilterInputStream"))
          .transform(new TaintTransformers.FilterStreamTransformer())
          .type(named("java.io.FilterOutputStream"))
          .transform(new TaintTransformers.FilterStreamTransformer())
          // Text readers: a line / UTF read returns a fresh String decoded from the stream it
          // wraps, so the read has to inherit the stream's marks (R8). StringReader and the
          // InputStreamReader family also re-export the text they were built over, so a reader
          // chain (StringReader -> BufferedReader, InputStreamReader -> read(char[])) keeps the
          // flow instead of ending at the reader's constructor.
          .type(named("java.io.BufferedReader"))
          .transform(new TaintTransformers.ReaderOnlyTransformer())
          .type(named("java.io.StringReader"))
          .transform(new TaintTransformers.ReaderOnlyTransformer())
          .type(named("java.io.InputStreamReader"))
          .transform(new TaintTransformers.ReaderOnlyTransformer())
          .type(named("java.io.DataInputStream"))
          .transform(new TaintTransformers.ReaderTransformer())
          // DataOutputStream.writeUTF / writeInt write through to the wrapped stream; the
          // constructor link lets the wrapped stream carry the value's origin.
          .type(named("java.io.DataOutputStream"))
          .transform(new TaintTransformers.WriterOnlyTransformer())
          // Text writers: a StringWriter's body, or the carrier behind an OutputStreamWriter,
          // receives the written text; toString()/the carrier then re-exports it.
          .type(named("java.io.StringWriter"))
          .transform(new TaintTransformers.WriterOnlyTransformer())
          .type(named("java.io.OutputStreamWriter"))
          .transform(new TaintTransformers.WriterOnlyTransformer())
          .type(named("java.io.BufferedWriter"))
          .transform(new TaintTransformers.WriterOnlyTransformer())
          // NIO: a CharsetEncoder/Decoder's buffer output, and the caller-owned array a
          // ByteBuffer/CharBuffer.get() fills (the charset round trip that ends every chain).
          .type(named("java.nio.charset.CharsetEncoder"))
          .transform(new TaintTransformers.CharsetCodecTransformer())
          .type(named("java.nio.charset.CharsetDecoder"))
          .transform(new TaintTransformers.CharsetCodecTransformer())
          .type(named("java.nio.ByteBuffer"))
          .transform(new TaintTransformers.BufferTransformer())
          .type(named("java.nio.CharBuffer"))
          .transform(new TaintTransformers.BufferTransformer())
          // The JDK serialization round trip: writeObject links the stream to the value, and
          // readObject rebuilds the object from the stream's bytes.
          .type(named("java.io.ObjectOutputStream"))
          .transform(new TaintTransformers.ObjectStreamTransformer())
          .type(named("java.io.ObjectInputStream"))
          .transform(new TaintTransformers.ObjectStreamTransformer())
          // The properties table: a parser boundary that a case loads attacker text into and
          // reads back out through getProperty.
          .type(named("java.util.Properties"))
          .transform(new TaintTransformers.PropertiesTransformer())
          // A scanner token is a substring of the source the scanner was built over; the read
          // methods are woven because the JDK constructor is not.
          .type(named("java.util.Scanner"))
          .transform(new TaintTransformers.ScannerTransformer())
          .installOn(instrumentation);
      // The builder above arms its matchers lazily: it sees a type only when that type is first
      // loaded after the builder installed. Every class listed here is defined by the JVM at
      // startup, long before the agent runs (java.util.stream.*, io.*, nio.* and the boxed
      // numbers are all reachable from the bootstrap path), so the lazy matcher never fires and
      // the transform is silently skipped. The first builder avoids this with the rawHooked()
      // retransform sweep; the second builder had no equivalent, which is why
      // String.codePoints().toArray(), ByteArrayInputStream.read(byte[]), and the GZIP/Zip
      // read-back all came out CLEAN although their advice was written and correct.
      //
      // Retransforming after install applies the builder's transform to each already-defined
      // class: the transformer chain runs against the current bytecode, so this is the same
      // rewrite a later load would have received.
      for (Class<?> c : instrumentation.getAllLoadedClasses()) {
        String n = c.getName();
        if (secondBuilderHooked(n) && instrumentation.isModifiableClass(c)) {
          try {
            instrumentation.retransformClasses(c);
          } catch (Throwable skipped) {
            // one class refusing must not stop the rest; the remaining hooks still apply
          }
        }
      }
    } catch (Throwable ignored) {
      // number rendering and code-point streams are additive; string tracking still works
    }

    // The JDK fold classes (Base64 encoder/decoder) are Java 21 bytecode the AgentBuilder does not
    // reliably re-define; a raw transformer + retransform hooks them (verified).
    try {
      instrumentation.addTransformer(TaintFoldTransformer.INSTANCE, true);
      for (Class<?> c : instrumentation.getAllLoadedClasses()) {
        String n = c.getName();
        if ((n.equals("java.util.Base64$Decoder") || n.equals("java.util.Base64$Encoder")
                || n.equals("java.util.Arrays")
                || n.equals("java.lang.StringBuilder") || n.equals("java.lang.StringBuffer"))
            && instrumentation.isModifiableClass(c)) {
          instrumentation.retransformClasses(c);
        }
      }
      java.util.Arrays.copyOf(new char[0], 0); // force-load Arrays
      new java.lang.StringBuilder("x");        // force-load StringBuilder
      new java.lang.StringBuffer("x");         // force-load StringBuffer
      // Base64 may not be loaded yet; force-load then retransform so the hooks apply either way.
      java.util.Base64.getEncoder();
      java.util.Base64.getDecoder();
      // The text reader/writer families are often defined before the agent installs; a class the
      // JVM already defined at startup is not picked up by the builder's lazily-armed matchers.
      // Force-load then retransform them so their constructor/read/write advice applies even on
      // a JVM where the application classpath loaded them first.
      try {
        new java.io.StringWriter();
        new java.io.OutputStreamWriter(new java.io.ByteArrayOutputStream());
        new java.io.BufferedWriter(new java.io.StringWriter());
        new java.io.StringReader("x");
        new java.io.InputStreamReader(new java.io.ByteArrayInputStream(new byte[0]));
        new java.io.BufferedReader(new java.io.StringReader("x"));
        new java.util.Properties();
        new java.util.Scanner("x").close();
        // Piped streams connect through a constructor the builder's generic InputStream/OutputStream
        // matcher does not cover; force-load the pair so the raw PipedInputStream hook applies.
        java.io.PipedOutputStream pipedOut = new java.io.PipedOutputStream();
        new java.io.PipedInputStream(pipedOut, 1);
        // The JDK's DOM parser: force-load the builder and the node classes it produces so the
        // raw xerces hooks apply (they are com.sun.*, which the main weave policy excludes).
        javax.xml.parsers.DocumentBuilder domBuilder =
            javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder();
        domBuilder.parse(new java.io.ByteArrayInputStream(new byte[0]));
        // CompletableFuture is defined at startup; force-load and retransform it for the
        // cross-thread link hooks (thenApply/complete/get).
        java.util.concurrent.CompletableFuture.completedFuture("x");
        // The object streams: a serialized round trip links the stream to the value so a read-back
        // can align elements/fields. Force-load them so the raw retransform hooks apply.
        java.io.ObjectOutputStream oos =
            new java.io.ObjectOutputStream(new java.io.ByteArrayOutputStream());
        oos.writeObject("x");
        oos.close();
      } catch (Throwable ignored) {
        // a closed/absent class is not fatal; the remaining hooks still apply
      }
      // Force-load the NIO buffers too: their wrap factory is raw-hooked below.
      try {
        java.nio.CharBuffer.wrap("x");
        java.nio.ByteBuffer.wrap(new byte[0]);
      } catch (Throwable ignored) {
        // absent/refused is not fatal
      }
      for (Class<?> c : instrumentation.getAllLoadedClasses()) {
        String n = c.getName();
        if ((rawHooked(n)) && instrumentation.isModifiableClass(c)) {
          try {
            instrumentation.retransformClasses(c);
          } catch (Throwable skipped) {
            // the builder may already have rewritten it; one class refusing must not stop the rest
          }
        }
      }
    } catch (Throwable ignored) {
      // fold hooks are optional; taint still works without them
    }

    installArrayStore(instrumentation);

    // Derived-number arithmetic: an application class's IADD/ISUB/… results are attacker-derived
    // when an operand was parsed request data. Off by default (it costs a rewrite of every such
    // instruction); enabled with -Dweavergirl.taint.derivedArithmetic=true.
    if (Boolean.getBoolean(DerivedArithmeticTransformer.ENABLE_PROPERTY)) {
      try {
        final DerivedArithmeticTransformer arithmetic = new DerivedArithmeticTransformer(true);
        instrumentation.addTransformer(arithmetic, true);
        // The sweep below covers classes that are already loaded. A class defined later is picked
        // up by the transformer when it loads — but only when the class loader asks for it before
        // the loader defines it; the bench's own Shapes class is defined while starting up, before
        // the taint (or application) instrumentation is in place for it, so it has to be
        // retransformed explicitly. A daemon does one pass a little later, by which time the
        // application's classes are all defined, and does not race the startup path.
        final Instrumentation handle = instrumentation;
        Thread sweep = new Thread(new Runnable() {
          @Override
          public void run() {
            try {
              Thread.sleep(2500);
            } catch (InterruptedException ignored) {
              Thread.currentThread().interrupt();
              return;
            }
            sweepLoaded(handle, arithmetic);
          }
        }, "weaver-girl-derived-arithmetic-sweep");
        sweep.setDaemon(true);
        sweep.start();
      } catch (Throwable ignored) {
        // derived arithmetic is additive; the rest of taint still works without it
      }
    }
  }

  /**
   * The classes the taint builders target that are defined before the agent installs.
   *
   * <p>{@link TaintFoldTransformer} raw-hooks a narrow set (its constructor/wrap rewrite needs the
   * class retransformed after the transformer is installed, because these are all defined before
   * the agent installs and the builder's lazy matchers never see them). The second {@code
   * AgentBuilder} has the same problem for a much larger set — the stream plumbing, the boxed
   * numbers, the zip streams — and had no equivalent sweep, so every one of those transforms
   * silently did nothing on a normal JVM. See {@code docs/taint-weaving-gaps.md}.
   *
   * <p>Matched by exact name or by {@code name + "$"} prefix so the nested classes a builder
   * transform reaches indirectly ({@code IntPipeline$Head}, the {@code GZIPInputStream} inner
   * classes) are swept too.
   */
  private static boolean secondBuilderHooked(String n) {
    for (int i = 0; i < SECOND_BUILDER_TYPES.length; i++) {
      String type = SECOND_BUILDER_TYPES[i];
      if (n.equals(type) || n.startsWith(type + "$")) {
        return true;
      }
    }
    return false;
  }

  /**
   * Every {@code .type(named(...))} the second {@code AgentBuilder} in {@link #instrumentJdk}
   * installs, kept next to the sweep in {@link #secondBuilderHooked}. A type added to the builder
   * without being added here will silently not be woven on a JVM that already defined it.
   */
  private static final String[] SECOND_BUILDER_TYPES = {
    "java.util.stream.IntPipeline",
    "java.util.stream.ReferencePipeline",
    "java.lang.Integer",
    "java.lang.Long",
    "java.lang.Short",
    "java.lang.Byte",
    "java.lang.Double",
    "java.lang.Float",
    "java.lang.Character",
    "java.io.ByteArrayOutputStream",
    "java.io.ByteArrayInputStream",
    "java.util.zip.GZIPInputStream",
    "java.util.zip.InflaterInputStream",
    "java.util.zip.ZipInputStream",
    "java.util.zip.ZipOutputStream",
    "java.io.BufferedInputStream",
    "java.io.BufferedOutputStream",
    "java.io.PipedInputStream",
    "java.io.PipedOutputStream",
    "java.io.FilterInputStream",
    "java.io.FilterOutputStream",
    "java.io.BufferedReader",
    "java.io.StringReader",
    "java.io.InputStreamReader",
    "java.io.DataInputStream",
    "java.io.DataOutputStream",
    "java.io.StringWriter",
    "java.io.OutputStreamWriter",
    "java.io.BufferedWriter",
    "java.nio.charset.CharsetEncoder",
    "java.nio.charset.CharsetDecoder",
    "java.nio.ByteBuffer",
    "java.nio.CharBuffer",
    "java.io.ObjectOutputStream",
    "java.io.ObjectInputStream",
    "java.util.Properties",
    "java.util.Scanner"
  };

  /**
   * The JDK classes {@link TaintFoldTransformer} raw-hooks. Its constructor/wrap rewrite needs the
   * class retransformed after the transformer is installed, because these are all defined before
   * the agent installs (the builder's lazy matchers never see them).
   */
  private static boolean rawHooked(String n) {
    return n.equals("java.util.Base64$Decoder") || n.equals("java.util.Base64$Encoder")
        || n.equals("java.util.Arrays")
        || n.equals("java.lang.StringBuilder") || n.equals("java.lang.StringBuffer")
        || n.equals("java.io.StringWriter") || n.equals("java.io.OutputStreamWriter")
        || n.equals("java.io.BufferedWriter") || n.equals("java.io.StringReader")
        || n.equals("java.io.InputStreamReader") || n.equals("java.io.BufferedReader")
        || n.equals("java.util.Properties") || n.equals("java.util.Scanner")
        || n.equals("java.io.DataInputStream") || n.equals("java.io.Reader")
        || n.equals("java.io.PipedInputStream")
        || n.equals("java.util.concurrent.CompletableFuture")
        || n.equals("java.io.ObjectOutputStream") || n.equals("java.io.ObjectInputStream")
        || n.equals("com.sun.org.apache.xerces.internal.jaxp.DocumentBuilderImpl")
        || n.equals("com.sun.org.apache.xerces.internal.dom.ParentNode")
        || n.equals("com.sun.org.apache.xerces.internal.dom.NodeImpl")
        || n.equals("java.io.DataOutputStream")
        || n.equals("java.nio.CharBuffer") || n.equals("java.nio.ByteBuffer");
  }

  private static void installArrayStore(Instrumentation instrumentation) {
    if (!Boolean.getBoolean(ArrayStoreTransformer.ENABLE_PROPERTY)) {
      return;
    }
    try {
      final ArrayStoreTransformer store = new ArrayStoreTransformer(true);
      instrumentation.addTransformer(store, true);
      final Instrumentation handle = instrumentation;
      Thread sweep = new Thread(new Runnable() {
        @Override
        public void run() {
          try {
            Thread.sleep(2500);
          } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            return;
          }
          for (Class<?> c : handle.getAllLoadedClasses()) {
            if (excludedFromArithmetic(c.getName()) || c.getName().startsWith("java.")
                || c.getName().startsWith("jdk.") || c.getName().startsWith("sun.")
                || handle.isModifiableClass(c) == false) {
              continue;
            }
            try {
              handle.retransformClasses(c);
            } catch (Throwable skipped) {
              // one class refusing the rewrite must not stop the rest
            }
          }
        }
      }, "weaver-girl-array-store-sweep");
      sweep.setDaemon(true);
      sweep.start();
    } catch (Throwable ignored) {
      // array element marking is additive; the rest of taint still works without it
    }
  }

  /** Retransforms every loaded class the derived-arithmetic transformer would weave. */
  private static void sweepLoaded(Instrumentation instrumentation, DerivedArithmeticTransformer t) {
    for (Class<?> c : instrumentation.getAllLoadedClasses()) {
      if (!excludedFromArithmetic(c.getName()) && instrumentation.isModifiableClass(c)) {
        try {
          instrumentation.retransformClasses(c);
        } catch (Throwable skipped) {
          // one class refusing the rewrite must not stop the rest
        }
      }
    }
  }

  /** Whether a loaded class is outside the derived-arithmetic rewrite's scope. */
  private static boolean excludedFromArithmetic(String name) {
    String internal = name.replace('.', '/');
    return name.startsWith("java.")
        || name.startsWith("jdk.")
        || name.startsWith("sun.")
        || name.startsWith("com.github.cc11001100.weavergirl.")
        || name.startsWith("net.bytebuddy.")
        || internal.startsWith("org/eclipse/jetty")
        || internal.startsWith("h2/")
        || internal.startsWith("com/h2database/")
        || internal.startsWith("org/slf4j");
  }
}
