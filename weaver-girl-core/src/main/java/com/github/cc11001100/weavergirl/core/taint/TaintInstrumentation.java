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
          .type(named("java.util.zip.GZIPOutputStream"))
          .transform(new TaintTransformers.FilterStreamTransformer())
          .type(named("java.util.zip.DeflaterOutputStream"))
          .transform(new TaintTransformers.FilterStreamTransformer())
          .type(named("java.util.zip.InflaterInputStream"))
          .transform(new TaintTransformers.FilterStreamTransformer())
          .type(named("java.util.zip.ZipInputStream"))
          .transform(new TaintTransformers.FilterStreamTransformer())
          .type(named("java.util.zip.ZipOutputStream"))
          .transform(new TaintTransformers.FilterStreamTransformer())
          // Text readers: a line / UTF read returns a fresh String decoded from the stream it
          // wraps, so the read has to inherit the stream's marks (R8).
          .type(named("java.io.BufferedReader"))
          .transform(new TaintTransformers.ReaderTransformer())
          .type(named("java.io.DataInputStream"))
          .transform(new TaintTransformers.ReaderTransformer())
          .installOn(instrumentation);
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
      for (Class<?> c : instrumentation.getAllLoadedClasses()) {
        String n = c.getName();
        if ((n.equals("java.util.Base64$Decoder") || n.equals("java.util.Base64$Encoder")
                || n.equals("java.util.Arrays")
                || n.equals("java.lang.StringBuilder") || n.equals("java.lang.StringBuffer"))
            && instrumentation.isModifiableClass(c)) {
          instrumentation.retransformClasses(c);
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
