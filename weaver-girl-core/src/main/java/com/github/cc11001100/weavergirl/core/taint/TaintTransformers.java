package com.github.cc11001100.weavergirl.core.taint;

import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.matcher.ElementMatchers;

/**
 * The six {@code AgentBuilder.Transformer}s that install the taint advice on {@code String},
 * {@code StringBuilder}/{@code StringBuffer}, the JDK executors, {@code ProcessBuilder} and
 * {@code Runtime}. Split out of {@code TaintInstrumentation}, which keeps {@code install()} and
 * {@code instrumentJdk()} (which instantiate these).
 *
 * @since 1.0.0
 */
public final class TaintTransformers {

  private TaintTransformers() {}

  public static class StringTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> typeBuilder,
        net.bytebuddy.description.type.TypeDescription typeDescription,
        ClassLoader classLoader,
        net.bytebuddy.utility.JavaModule module,
        java.security.ProtectionDomain protectionDomain) {
      return typeBuilder
          .visit(
              Advice.to(TaintAdvice.StringConcatAdvice.class)
                  .on(named("concat").and(takesArguments(String.class))))
          .visit(
              Advice.to(TaintAdvice.StringSubstringAdvice.class)
                  .on(named("substring").and(takesArguments(int.class, int.class))))
          .visit(
              Advice.to(TaintAdvice.StringSubstringBeginAdvice.class)
                  .on(named("substring").and(takesArguments(int.class))))
          // Transforms that produce a new string: whole-result propagation keeps the flow even
          // when the source offsets cannot be mapped cheaply.
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("trim")))
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("strip")))
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("stripLeading")))
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("stripTrailing")))
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("toUpperCase")))
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("toLowerCase")))
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("replace")))
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("replaceAll")))
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("replaceFirst")))
          .visit(Advice.to(TaintAdvice.StringJoinAdvice.class).on(named("join")))
          // Array round trips: a string copied into chars (or bytes) and back keeps the flow.
          .visit(
              Advice.to(TaintAdvice.StringArrayConstructorAdvice.class)
                  .on(
                      ElementMatchers.isConstructor()
                          .and(
                              ElementMatchers.takesArgument(0, char[].class)
                                  .or(ElementMatchers.takesArgument(0, byte[].class)))))
          .visit(
              Advice.to(TaintAdvice.StringToCharArrayAdvice.class)
                  .on(named("toCharArray").and(takesArguments(0))))
          .visit(
              Advice.to(TaintAdvice.StringGetBytesAdvice.class)
                  .on(named("getBytes").and(ElementMatchers.returns(byte[].class))))
          // getChars writes into a caller-owned array instead of allocating a new one.
          .visit(
              Advice.to(TaintAdvice.StringGetCharsAdvice.class)
                  .on(
                      named("getChars")
                          .and(
                              takesArguments(
                                  int.class, int.class, char[].class, int.class))))
          // Copy constructors: String(String|StringBuilder|StringBuffer|CharSequence) and
          // String(int[] codePoints). The result inherits the argument's flow.
          .visit(
              Advice.to(TaintAdvice.StringCharSequenceConstructorAdvice.class)
                  .on(
                      ElementMatchers.isConstructor()
                          .and(
                              ElementMatchers.takesArgument(0, java.lang.String.class)
                                  .or(ElementMatchers.takesArgument(0, java.lang.StringBuilder.class))
                                  .or(ElementMatchers.takesArgument(0, java.lang.StringBuffer.class))
                                  .or(ElementMatchers.takesArgument(0, java.lang.CharSequence.class)))))
          .visit(
              Advice.to(TaintAdvice.StringCodePointConstructorAdvice.class)
                  .on(ElementMatchers.isConstructor().and(ElementMatchers.takesArgument(0, int[].class))))
          // String.intern() hands back a canonical instance of the same text.
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("intern")))
          // String.valueOf(object/char[]) is the non-concat way application code renders a value.
          .visit(
              Advice.to(TaintAdvice.StringValueOfAdvice.class)
                  .on(named("valueOf").and(ElementMatchers.returns(String.class)))
          )
          // The static deformation points: format loses offsets, split scatters slices across
          // pieces. Both keep tainted-ness on the whole result, so a value transformed on the way
          // to a sink no longer silently loses its mark.
          .visit(
              Advice.to(TaintAdvice.StringFormatAdvice.class)
                  .on(
                      named("format")
                          .and(ElementMatchers.returns(String.class))
                          .and(
                              ElementMatchers.takesArguments(String.class, Object[].class)
                                  .or(
                                      ElementMatchers.takesArguments(
                                          java.util.Locale.class,
                                          String.class,
                                          Object[].class)))))
          .visit(
              Advice.to(TaintAdvice.StringSplitAdvice.class)
                  .on(named("split").and(ElementMatchers.returns(String[].class))));
    }
  }

  /** {@code Arrays.copyOf(char[],int)}: the new array carries the source window's taint. */
  public static class ArraysTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> tb,
        net.bytebuddy.description.type.TypeDescription td, ClassLoader cl,
        net.bytebuddy.utility.JavaModule m, java.security.ProtectionDomain pd) {
      return tb.visit(
          Advice.to(TaintAdvice.ArraysCopyOfCharAdvice.class)
              .on(named("copyOf").and(takesArguments(char[].class, int.class))));
    }
  }

  public static class StringBuilderTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> typeBuilder,
        net.bytebuddy.description.type.TypeDescription typeDescription,
        ClassLoader classLoader,
        net.bytebuddy.utility.JavaModule module,
        java.security.ProtectionDomain protectionDomain) {
      return typeBuilder
          .visit(
              Advice.to(TaintAdvice.StringBuilderAppendStringAdvice.class)
                  .on(named("append").and(takesArguments(String.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderAppendCharSequenceAdvice.class)
                  .on(named("append").and(takesArguments(CharSequence.class))))
          // append(StringBuffer) is a distinct overload; a StringBuffer argument would otherwise
          // be appended without the advice seeing it.
          .visit(
              Advice.to(TaintAdvice.StringBuilderAppendCharSequenceAdvice.class)
                  .on(named("append").and(takesArguments(StringBuffer.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderAppendSliceAdvice.class)
                  .on(
                      named("append")
                          .and(takesArguments(CharSequence.class, int.class, int.class))))
          .visit(
              Advice.to(TaintAdvice.CharSequenceContainerConstructorAdvice.class)
                  .on(
                      ElementMatchers.isConstructor()
                          .and(
                              ElementMatchers.takesArgument(0, java.lang.String.class)
                                  .or(ElementMatchers.takesArgument(0, java.lang.CharSequence.class)))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderSubstringAdvice.class)
                  .on(named("substring").and(takesArguments(int.class, int.class))
                      .and(ElementMatchers.returns(String.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderGetCharsAdvice.class)
                  .on(named("getChars").and(
                      takesArguments(int.class, int.class, char[].class, int.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderToStringAdvice.class)
                  .on(named("toString").and(takesArguments(0))))
          // Mutations move text, so the ranges must move with it; a stale range would report a
          // slice that no longer holds the payload.
          .visit(
              Advice.to(TaintAdvice.StringBuilderDeleteAdvice.class)
                  .on(named("delete").and(takesArguments(int.class, int.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderDeleteCharAtAdvice.class)
                  .on(named("deleteCharAt").and(takesArguments(int.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderInsertAdvice.class)
                  .on(named("insert").and(takesArguments(int.class, String.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderInsertCharSequenceAdvice.class)
                  .on(named("insert").and(takesArguments(int.class, CharSequence.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderReplaceAdvice.class)
                  .on(named("replace").and(takesArguments(int.class, int.class, String.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderSetLengthAdvice.class)
                  .on(named("setLength").and(takesArguments(int.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderReverseAdvice.class)
                  .on(named("reverse").and(takesArguments(0))))
          // A builder seeded from a tainted string starts tainted; append(Object) and the char[]
          // overloads cover the values whose text the advice cannot read directly.
          .visit(
              Advice.to(TaintAdvice.StringBuilderAppendObjectAdvice.class)
                  .on(named("append").and(takesArguments(Object.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderAppendArrayAdvice.class)
                  .on(named("append").and(takesArguments(char[].class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderAppendArrayRangeAdvice.class)
                  .on(named("append").and(takesArguments(char[].class, int.class, int.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderSetCharAtAdvice.class)
                  .on(named("setCharAt").and(takesArguments(int.class, char.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderInsertObjectAdvice.class)
                  .on(named("insert").and(takesArguments(int.class, Object.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderInsertArrayAdvice.class)
                  .on(named("insert").and(takesArguments(int.class, char[].class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderInsertArrayRangeAdvice.class)
                  .on(
                      named("insert")
                          .and(
                              takesArguments(
                                  int.class, char[].class, int.class, int.class))));
    }
  }

  public static class ExecutorTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> typeBuilder,
        net.bytebuddy.description.type.TypeDescription typeDescription,
        ClassLoader classLoader,
        net.bytebuddy.utility.JavaModule module,
        java.security.ProtectionDomain protectionDomain) {
      return typeBuilder
          .visit(
              Advice.to(TaintAdvice.ExecutorExecuteAdvice.class)
                  .on(named("execute").and(takesArguments(Runnable.class))))
          // ForkJoinPool overrides submit() and never routes it through execute(), so the task
          // has to be wrapped at each declared overload.
          .visit(
              Advice.to(TaintAdvice.ForkJoinSubmitCallableAdvice.class)
                  .on(named("submit").and(takesArguments(java.util.concurrent.Callable.class))))
          .visit(
              Advice.to(TaintAdvice.ForkJoinSubmitRunnableAdvice.class)
                  .on(named("submit").and(takesArguments(Runnable.class))))
          .visit(
              Advice.to(TaintAdvice.ForkJoinSubmitRunnableResultAdvice.class)
                  .on(
                      named("submit")
                          .and(takesArguments(Runnable.class, Object.class))));
    }
  }

  public static class ScheduledExecutorTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> typeBuilder,
        net.bytebuddy.description.type.TypeDescription typeDescription,
        ClassLoader classLoader,
        net.bytebuddy.utility.JavaModule module,
        java.security.ProtectionDomain protectionDomain) {
      return typeBuilder
          .visit(
              Advice.to(TaintAdvice.ExecutorExecuteAdvice.class)
                  .on(
                      named("schedule")
                          .and(
                              takesArguments(
                                  Runnable.class,
                                  long.class,
                                  java.util.concurrent.TimeUnit.class))))
          .visit(
              Advice.to(TaintAdvice.ForkJoinSubmitCallableAdvice.class)
                  .on(
                      named("schedule")
                          .and(
                              takesArguments(
                                  java.util.concurrent.Callable.class,
                                  long.class,
                                  java.util.concurrent.TimeUnit.class))));
    }
  }

  public static class ProcessBuilderTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> typeBuilder,
        net.bytebuddy.description.type.TypeDescription typeDescription,
        ClassLoader classLoader,
        net.bytebuddy.utility.JavaModule module,
        java.security.ProtectionDomain protectionDomain) {
      return typeBuilder.visit(
          Advice.to(TaintAdvice.ProcessBuilderStartAdvice.class)
              .on(named("start").and(takesArguments(0))));
    }
  }

  public static class RuntimeTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> typeBuilder,
        net.bytebuddy.description.type.TypeDescription typeDescription,
        ClassLoader classLoader,
        net.bytebuddy.utility.JavaModule module,
        java.security.ProtectionDomain protectionDomain) {
      return typeBuilder.visit(
          Advice.to(TaintAdvice.RuntimeExecAdvice.class).on(named("exec")));
    }
  }
}
