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
            .transform(new TaintTransformers.ScheduledExecutorTransformer());

    builder.installOn(instrumentation);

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
  }
}
