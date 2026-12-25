package com.github.cc11001100.weavergirl.core.taint;

import com.github.cc11001100.weavergirl.api.taint.TaintBridge;
import com.github.cc11001100.weavergirl.api.taint.TaintPropagation;
import net.bytebuddy.asm.Advice;

/**
 * The taint {@code @Advice} classes inlined into {@code java.lang.String}, {@code StringBuilder} and
 * {@code ProcessBuilder}/{@code Runtime}. Split out of {@code TaintInstrumentation} so the advice code
 * (which is the bulk of the taint instrumentation) has its own file and its own reason to change.
 *
 * <p>Every class here stays {@code public}: the advice is inlined into JDK methods, where a
 * non-public member the woven bytecode touches raises {@code IllegalAccessError}. The
 * {@code ...Transformer} classes that reference these live in {@link TaintTransformers}.
 *
 * @since 1.0.0
 */
public final class TaintAdvice {

  private TaintAdvice() {}

  public static class StringArrayConstructorAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      // The guard is probed and released immediately: ByteBuddy cannot attach exit advice that
      // runs on a throwable to a constructor, so holding it across the body would strand it
      // whenever the bounds check throws. Probing still keeps nested advice (and the bridge's own
      // static initialiser) from re-entering propagation.
      boolean active = TaintBridge.tryEnter();
      TaintBridge.release(active);
      return active;
    }

    @Advice.OnMethodExit
    public static void exit(
        @Advice.This String self,
        @Advice.AllArguments Object[] args,
        @Advice.Enter boolean active) {
      if (active) {
        TaintPropagation.propagateFromArray(self, args);
      }
    }
  }

  public static class StringToCharArrayAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This String self, @Advice.Return char[] result, @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null) {
          TaintPropagation.propagateToCharArray(result, self);
          TaintPropagation.propagateElementCodes(result, self);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringGetBytesAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This String self, @Advice.Return byte[] result, @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null) {
          TaintPropagation.propagate(self, result);
          TaintPropagation.propagateElementCodes(result, self);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringValueOfAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.AllArguments Object[] args,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        // String.valueOf(String) hands back the very same instance: it already carries the mark,
        // and identity comparison is the only correct check here (not String.equals).
        if (result == null
            || args == null
            || args.length == 0
            || TaintBridge.isSameInstance(result, args[0])) {
          return;
        }
        if (args[0] instanceof char[]) {
          TaintPropagation.propagateFromArray(result, args);
        } else {
          TaintPropagation.propagateTransform(result, args);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code String.charAt(int)}: record that the character read at {@code index} came from a
   * tainted receiver. A {@code char} has no identity, so this registration is what lets a later
   * {@code append(char)} (the per-character rebuild loop) find where the character came from.
   */
  public static class StringCharAtAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This String self,
        @Advice.Argument(0) int index,
        @Advice.Return char result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        TaintPropagation.propagateCharCode(result, self);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code Character.toChars(int)}: the code point came from attacker text (registered by
   * {@code charAt}/{@code codePoints}), and the characters it renders are that text again. The
   * array whole-inherits the code point's registration, so the per-character rebuild
   * ({@code codePoints().forEach(cp -> append(Character.toChars(cp)))}), the hex/unicode encoders,
   * and a later {@code new String(chars)} all keep the flow.
   */
  public static class CharacterToCharsAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.Argument(0) int codePoint,
        @Advice.Return char[] result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null) {
          TaintPropagation.propagateNumberToCharArray(result, codePoint);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /** {@code StringBuilder/StringBuffer.append(char)}: stamp the one-char window from the registry. */
  public static class StringBuilderAppendCharAdvice {
    @Advice.OnMethodEnter
    public static int enter(@Advice.This CharSequence builder) {
      return TaintBridge.tryEnter() ? builder.length() : Integer.MIN_VALUE;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) char appended,
        @Advice.Enter int offset) {
      if (thrown != null) {
        TaintBridge.release(offset != Integer.MIN_VALUE);
        return;
      }
      if (offset == Integer.MIN_VALUE) {
        return;
      }
      try {
        TaintPropagation.propagateAppendChar(builder, appended, offset);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code StringBuilder/StringBuffer.append(primitive)} (int, long, float, double, boolean): the
   * JVM primitive overload is selected at the call site, so the {@code append(Object)} advice
   * never runs for it. The appended value may be a parsed request number or a number derived from
   * one; rendering it back into the builder keeps that origin.
   *
   * <p>{@code @Advice.Argument(0) Object} reads the primitive boxed, which is what the registry
   * keys on. Every primitive overload has one category-1 parameter, so one advice serves them all.
   */
  public static class StringBuilderAppendPrimitiveAdvice {
    @Advice.OnMethodEnter
    public static int enter(@Advice.This CharSequence builder) {
      return TaintBridge.tryEnter() ? builder.length() : Integer.MIN_VALUE;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) Object appended,
        @Advice.Enter int offset) {
      if (thrown != null) {
        TaintBridge.release(offset != Integer.MIN_VALUE);
        return;
      }
      if (offset == Integer.MIN_VALUE) {
        return;
      }
      try {
        TaintPropagation.propagateAppendPrimitive(
            builder, appended, offset, builder.length() - offset);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderAppendObjectAdvice {
    @Advice.OnMethodEnter
    public static int enter(@Advice.This CharSequence builder) {
      return TaintBridge.tryEnter() ? builder.length() : Integer.MIN_VALUE;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) Object appended,
        @Advice.Enter int offset) {
      if (thrown != null) {
        TaintBridge.release(offset != Integer.MIN_VALUE);
        return;
      }
      if (offset == Integer.MIN_VALUE) {
        return;
      }
      try {
        TaintPropagation.propagateAppendObject(builder, appended, offset, builder.length() - offset);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderAppendArrayAdvice {
    @Advice.OnMethodEnter
    public static int enter(@Advice.This CharSequence builder) {
      return TaintBridge.tryEnter() ? builder.length() : Integer.MIN_VALUE;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) char[] appended,
        @Advice.Enter int offset) {
      if (thrown != null) {
        TaintBridge.release(offset != Integer.MIN_VALUE);
        return;
      }
      if (offset == Integer.MIN_VALUE) {
        return;
      }
      try {
        TaintPropagation.propagateAppendArray(
            builder, appended, offset, 0, builder.length() - offset);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderAppendArrayRangeAdvice {
    @Advice.OnMethodEnter
    public static int enter(@Advice.This CharSequence builder) {
      return TaintBridge.tryEnter() ? builder.length() : Integer.MIN_VALUE;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) char[] appended,
        @Advice.Argument(1) int start,
        @Advice.Argument(2) int end,
        @Advice.Enter int offset) {
      if (thrown != null) {
        TaintBridge.release(offset != Integer.MIN_VALUE);
        return;
      }
      if (offset == Integer.MIN_VALUE) {
        return;
      }
      try {
        TaintPropagation.propagateAppendArray(builder, appended, offset, start, end - start);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderSetCharAtAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) int index,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        TaintPropagation.propagateSetCharAt(builder, index);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderInsertObjectAdvice {
    @Advice.OnMethodEnter
    public static int enter(@Advice.This CharSequence builder) {
      return TaintBridge.tryEnter() ? builder.length() : Integer.MIN_VALUE;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) int offset,
        @Advice.Argument(1) Object inserted,
        @Advice.Enter int before) {
      if (thrown != null) {
        TaintBridge.release(before != Integer.MIN_VALUE);
        return;
      }
      if (before == Integer.MIN_VALUE) {
        return;
      }
      try {
        TaintPropagation.propagateInsertValue(builder, offset, inserted, before);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringGetCharsAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This String self,
        @Advice.Argument(0) int srcBegin,
        @Advice.Argument(1) int srcEnd,
        @Advice.Argument(2) char[] dst,
        @Advice.Argument(3) int dstBegin,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        TaintPropagation.propagateToCharArray(dst, self, srcBegin, srcEnd, dstBegin);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderInsertArrayRangeAdvice {
    @Advice.OnMethodEnter
    public static int enter(@Advice.This CharSequence builder) {
      return TaintBridge.tryEnter() ? builder.length() : Integer.MIN_VALUE;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) int offset,
        @Advice.Argument(1) char[] inserted,
        @Advice.Argument(2) int start,
        @Advice.Argument(3) int count,
        @Advice.Enter int before) {
      if (thrown != null) {
        TaintBridge.release(before != Integer.MIN_VALUE);
        return;
      }
      if (before == Integer.MIN_VALUE) {
        return;
      }
      try {
        TaintPropagation.propagateInsertArray(builder, offset, inserted, start, count, before);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderInsertArrayAdvice {
    @Advice.OnMethodEnter
    public static int enter(@Advice.This CharSequence builder) {
      return TaintBridge.tryEnter() ? builder.length() : Integer.MIN_VALUE;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) int offset,
        @Advice.Argument(1) char[] inserted,
        @Advice.Enter int before) {
      if (thrown != null) {
        TaintBridge.release(before != Integer.MIN_VALUE);
        return;
      }
      if (before == Integer.MIN_VALUE) {
        return;
      }
      try {
        TaintPropagation.propagateInsertValue(builder, offset, inserted, before);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class ExecutorExecuteAdvice {
    @Advice.OnMethodEnter
    public static void enter(@Advice.Argument(value = 0, readOnly = false) Runnable task) {
      if (task != null) {
        task = TaintBridge.wrap(task);
      }
    }
  }

  /**
   * Wraps the task a {@code Thread} is constructed around, so a {@code new Thread(taintedTask)}
   * carries the request's scopes into the thread's {@code run()}.
   *
   * <p>{@code Thread} has no {@code execute}-style entry point to hook: the task is bound in the
   * constructor and only a few constructors take one. A taint scope opened for a request is lost the
   * moment the raw thread starts, and the product's only workaround was to call {@code Taint.wrap}
   * itself. This closes that gap where the executor advice cannot reach.
   */
  public static class ThreadRunnableAdvice {
    @Advice.OnMethodEnter
    public static void enter(@Advice.Argument(value = 0, readOnly = false) Runnable task) {
      if (task != null) {
        task = TaintBridge.wrap(task);
      }
    }
  }

  public static class ForkJoinSubmitCallableAdvice {
    @Advice.OnMethodEnter
    @SuppressWarnings("unchecked")
    public static void enter(
        @Advice.Argument(value = 0, readOnly = false)
            java.util.concurrent.Callable<Object> task) {
      if (task != null) {
        task = TaintBridge.wrap(task);
      }
    }
  }

  public static class ForkJoinSubmitRunnableAdvice {
    @Advice.OnMethodEnter
    public static void enter(@Advice.Argument(value = 0, readOnly = false) Runnable task) {
      if (task != null) {
        task = TaintBridge.wrap(task);
      }
    }
  }

  public static class ForkJoinSubmitRunnableResultAdvice {
    @Advice.OnMethodEnter
    public static void enter(@Advice.Argument(value = 0, readOnly = false) Runnable task) {
      if (task != null) {
        task = TaintBridge.wrap(task);
      }
    }
  }

  public static class StringConcatAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This String self,
        @Advice.Argument(0) String other,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        TaintPropagation.propagateConcat(result, self, other);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringSubstringAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This String self,
        @Advice.Argument(0) int begin,
        @Advice.Argument(1) int end,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        TaintPropagation.propagateSubstring(result, self, begin, end);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringSubstringBeginAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This String self,
        @Advice.Argument(0) int begin,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        TaintPropagation.propagateSubstring(result, self, begin);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderAppendStringAdvice {
    @Advice.OnMethodEnter
    public static int enter(@Advice.This CharSequence builder) {
      if (!TaintBridge.tryEnter()) {
        return Integer.MIN_VALUE;
      }
      return builder.length();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) String appended,
        @Advice.Enter int offset) {
      if (thrown != null) {
        TaintBridge.release(offset != Integer.MIN_VALUE);
        return;
      }
      if (offset == Integer.MIN_VALUE) {
        return;
      }
      try {
        TaintPropagation.propagateAppend(builder, appended, offset);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderAppendCharSequenceAdvice {
    @Advice.OnMethodEnter
    public static int enter(@Advice.This CharSequence builder, @Advice.Argument(0) CharSequence appended) {
      if (appended instanceof String || !TaintBridge.tryEnter()) {
        return Integer.MIN_VALUE;
      }
      return builder.length();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) CharSequence appended,
        @Advice.Enter int offset) {
      if (thrown != null) {
        TaintBridge.release(offset != Integer.MIN_VALUE);
        return;
      }
      if (offset == Integer.MIN_VALUE) {
        return;
      }
      try {
        TaintPropagation.propagateAppend(builder, appended, offset);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderToStringAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        TaintPropagation.propagateToString(result, builder);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringDerivedAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This String self,
        @Advice.AllArguments Object[] args,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null) {
          TaintPropagation.propagateTransform(result, self, args);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringJoinAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.AllArguments Object[] args,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null) {
          TaintPropagation.propagateJoin(result, args);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringFormatAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.AllArguments Object[] args,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null) {
          // args is the raw argument list: [format, values..] for the varargs form, or
          // [locale, format, values..]; either way every element is checked for taint.
          TaintPropagation.propagateFormat(result, args);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringSplitAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This String self,
        @Advice.Return String[] result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null) {
          TaintPropagation.propagateSplit(result, self);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderAppendSliceAdvice {
    @Advice.OnMethodEnter
    public static int enter(@Advice.This CharSequence builder) {
      if (!TaintBridge.tryEnter()) {
        return Integer.MIN_VALUE;
      }
      return builder.length();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) CharSequence appended,
        @Advice.Argument(1) int start,
        @Advice.Argument(2) int end,
        @Advice.Enter int offset) {
      if (thrown != null) {
        TaintBridge.release(offset != Integer.MIN_VALUE);
        return;
      }
      if (offset == Integer.MIN_VALUE) {
        return;
      }
      try {
        TaintPropagation.propagateAppendSlice(builder, appended, start, end, offset);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderDeleteAdvice {
    @Advice.OnMethodEnter
    public static int enter(@Advice.This CharSequence builder) {
      return TaintBridge.tryEnter() ? builder.length() : Integer.MIN_VALUE;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) int start,
        @Advice.Argument(1) int end,
        @Advice.Enter int before) {
      if (thrown != null) {
        TaintBridge.release(before != Integer.MIN_VALUE);
        return;
      }
      if (before == Integer.MIN_VALUE) {
        return;
      }
      try {
        TaintPropagation.propagateDelete(builder, start, end, before);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderDeleteCharAtAdvice {
    @Advice.OnMethodEnter
    public static int enter(@Advice.This CharSequence builder) {
      return TaintBridge.tryEnter() ? builder.length() : Integer.MIN_VALUE;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) int index,
        @Advice.Enter int before) {
      if (thrown != null) {
        TaintBridge.release(before != Integer.MIN_VALUE);
        return;
      }
      if (before == Integer.MIN_VALUE) {
        return;
      }
      try {
        TaintPropagation.propagateDelete(builder, index, index + 1, before);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderInsertAdvice {
    @Advice.OnMethodEnter
    public static int enter(@Advice.This CharSequence builder) {
      return TaintBridge.tryEnter() ? builder.length() : Integer.MIN_VALUE;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) int offset,
        @Advice.Argument(1) CharSequence inserted,
        @Advice.Enter int before) {
      if (thrown != null) {
        TaintBridge.release(before != Integer.MIN_VALUE);
        return;
      }
      if (before == Integer.MIN_VALUE) {
        return;
      }
      try {
        TaintPropagation.propagateInsert(builder, offset, inserted, before);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderInsertCharSequenceAdvice {
    @Advice.OnMethodEnter
    public static int enter(@Advice.This CharSequence builder) {
      return TaintBridge.tryEnter() ? builder.length() : Integer.MIN_VALUE;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) int offset,
        @Advice.Argument(1) CharSequence inserted,
        @Advice.Enter int before) {
      if (thrown != null) {
        TaintBridge.release(before != Integer.MIN_VALUE);
        return;
      }
      if (before == Integer.MIN_VALUE) {
        return;
      }
      try {
        TaintPropagation.propagateInsert(builder, offset, inserted, before);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderReplaceAdvice {
    @Advice.OnMethodEnter
    public static int enter(@Advice.This CharSequence builder) {
      return TaintBridge.tryEnter() ? builder.length() : Integer.MIN_VALUE;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) int start,
        @Advice.Argument(1) int end,
        @Advice.Argument(2) String inserted,
        @Advice.Enter int before) {
      if (thrown != null) {
        TaintBridge.release(before != Integer.MIN_VALUE);
        return;
      }
      if (before == Integer.MIN_VALUE) {
        return;
      }
      try {
        TaintPropagation.propagateReplace(builder, start, end, inserted, before);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderSetLengthAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) int newLength,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        TaintPropagation.propagateSetLength(builder, newLength);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code new String(String)} / {@code new String(StringBuilder|StringBuffer)} / the
   * {@code CharSequence} overloads: the result's text is the argument's text, so it whole-inherits
   * the argument's flow. Offsets are preserved one-to-one only when the argument is the same
   * length; whole-value is the safe choice for the copy constructors. (char[]/byte[] constructors
   * are handled by {@link StringArrayConstructorAdvice}.)
   */
  public static class StringCharSequenceConstructorAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      boolean active = TaintBridge.tryEnter();
      TaintBridge.release(active);
      return active;
    }

    @Advice.OnMethodExit
    public static void exit(
        @Advice.This String self,
        @Advice.AllArguments Object[] args,
        @Advice.Enter boolean active) {
      if (!active || self == null || args == null || args.length == 0) {
        return;
      }
      try {
        if (args[0] instanceof CharSequence) {
          TaintPropagation.propagateTransform(self, new Object[] {args[0]});
        }
      } catch (Throwable ignored) {
        // a copy constructor must never fail the call
      }
    }
  }

  /**
   * {@code new String(int[] codePoints, int offset, int count)} and {@code new String(int[])}:
   * the code points came from the caller's array, so the result whole-inherits the array's flow.
   */
  public static class StringCodePointConstructorAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      boolean active = TaintBridge.tryEnter();
      TaintBridge.release(active);
      return active;
    }

    @Advice.OnMethodExit
    public static void exit(
        @Advice.This String self,
        @Advice.AllArguments Object[] args,
        @Advice.Enter boolean active) {
      if (!active || self == null || args == null || args.length == 0) {
        return;
      }
      try {
        // propagateFromArray understands char[]/byte[] windows; for int[] code points fall back
        // to whole-value inheritance, which keeps the flow without reconstructing offsets.
        if (args[0] instanceof int[]) {
          TaintPropagation.propagateTransform(self, new Object[] {args[0]});
        } else {
          TaintPropagation.propagateFromArray(self, args);
        }
      } catch (Throwable ignored) {
        // see above
      }
    }
  }

  /**
   * {@code new StringBuilder(String|CharSequence)} / {@code new StringBuffer(...)} /
   * {@code new ArrayList(...)} style constructors that copy an input: the new container
   * whole-inherits the input's flow so a builder built from a tainted value stays tainted.
   */
  public static class CharSequenceContainerConstructorAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      boolean active = TaintBridge.tryEnter();
      TaintBridge.release(active);
      return active;
    }

    @Advice.OnMethodExit
    public static void exit(
        @Advice.This Object self,
        @Advice.AllArguments Object[] args,
        @Advice.Enter boolean active) {
      if (!active || self == null || args == null || args.length == 0) {
        return;
      }
      try {
        if (self instanceof CharSequence && args[0] instanceof CharSequence) {
          // The builder's text is the argument's text, one-for-one: keep the argument's slices
          // instead of stamping the whole builder, so a clean prefix stays clean.
          //
          // A {String,StringBuilder,StringBuffer} constructor copies its argument by calling the
          // builder's own woven {@code append}, which already wrote exactly these slices onto the
          // value being constructed. The exit advice then describes the same edit a second time.
          // Skipping it while the value already carries slices keeps one event per real operation:
          // measured before the skip, {@code new StringBuilder(sb).toString()} reported
          // [APPEND, KEEP, KEEP] for two operations, and now [APPEND, KEEP].
          if (!TaintBridge.hasAnyMark(self)) {
            TaintPropagation.propagateSliceCopy((CharSequence) self, (CharSequence) args[0]);
          }
        }
      } catch (Throwable ignored) {
        // a container constructor must never fail
      }
    }
  }

  /**
   * {@code StringBuilder.getChars(int,int,char[],int)} (Java 9+): writes the builder's window into
   * a caller-owned array, exactly as String.getChars does, so the same range math moves the taint.
   */
  public static class StringBuilderGetCharsAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) int srcBegin,
        @Advice.Argument(1) int srcEnd,
        @Advice.Argument(2) char[] dest,
        @Advice.Argument(3) int destOffset,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (dest != null) {
          TaintPropagation.propagateToCharArray(dest, builder, srcBegin, srcEnd, destOffset);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code StringBuilder.substring(from,to)} / {@code subSequence(from,to)}: a fresh String carrying
   * the builder's window, so the standard substring range math applies.
   */
  public static class StringBuilderSubstringAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) int begin,
        @Advice.Argument(1) int end,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null) {
          TaintPropagation.propagateSubstring(result, builder, begin, end);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringBuilderReverseAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        TaintPropagation.propagateReverse(builder);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /** Arrays.copyOf(char[],int): exact slice copy from the source array's window. */
  public static class ArraysCopyOfCharAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.Argument(0) char[] source,
        @Advice.Argument(1) int length,
        @Advice.Return char[] result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) return;
      try {
        if (result != null && source != null) {
          TaintPropagation.propagateArrayCopy(result, source, 0, Math.min(source.length, length));
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class ProcessBuilderStartAdvice {
    /**
     * {@code @Advice.This Object}, not {@code ProcessBuilder}: advice is inlined into
     * {@code java.lang.ProcessBuilder}, which the bootstrap loader defines, and a parameter typed
     * {@code ProcessBuilder} forces the inlined code to resolve that type where it is not (and
     * would define a second copy if it were). The command list is read reflectively instead.
     */
    @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
    public static boolean enter(@Advice.This Object builder) {
      boolean entered = TaintBridge.beginExecObservation();
      if (entered) {
        try {
          TaintPropagation.observeCommandValue(
              ((ProcessBuilder) builder).command());
        } catch (Throwable ignored) {
          // A ProcessBuilder the advice cannot read: no command finding, never an app error.
        }
      }
      return TaintBridge.suppressProcessStart || TaintBridge.blockThrows();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit() {
      TaintBridge.endExecObservation();
    }
  }

  public static class RuntimeExecAdvice {
    @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
    public static boolean enter(@Advice.AllArguments Object[] args) {
      boolean entered = TaintBridge.beginExecObservation();
      if (entered && args != null) {
        for (Object arg : args) {
          TaintPropagation.observeCommandValue(arg);
        }
      }
      return TaintBridge.suppressProcessStart || TaintBridge.blockThrows();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit() {
      TaintBridge.endExecObservation();
    }
  }
  /**
   * {@code CharSequence.subSequence(int,int)}: the returned text is a window of the receiver, so
   * the receiver's slices move into it instead of the whole result being stamped.
   */
  public static class StringSubSequenceAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This String self,
        @Advice.Argument(0) int begin,
        @Advice.Argument(1) int end,
        @Advice.Return CharSequence result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        TaintPropagation.propagateSubsequence(result, self, begin, end);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code String.repeat(int)}: the result is the receiver laid down {@code count} times, so each
   * copy's slices are the receiver's slices shifted by {@code copy * receiver.length()}. The exact
   * rebuild keeps a clean prefix clean in every copy; the whole-value fallback would mark text the
   * application never repeated from attacker data.
   *
   * <p>The {@code repeat} overload that takes no count (none exists today) is not woven; the matcher
   * pins {@code takesArguments(int.class)} so a future signature change cannot silently mis-bind.
   */
  public static class StringRepeatAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This String self,
        @Advice.Argument(0) int count,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result == null) {
          return;
        }
        // repeat(0) and a repeat of the empty receiver are the empty string — an exact empty
        // answer, not a failed rebuild. propagateRepeat answers true for them and clears the
        // target, so a value holding no attacker text is never stamped whole.
        if (!TaintPropagation.propagateRepeat(result, self, count)) {
          // The mapping could not be rebuilt (a source whose shape the slice model cannot
          // project): keep the flow with a whole-value mark instead of dropping it.
          TaintPropagation.propagateTransform(result, self);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code String.trim()} / {@code strip*()}: the result is a window of the receiver, so the slices
   * move instead of being re-stamped whole. Knowing which characters the JDK removed is what lets a
   * payload that lived only in the removed whitespace drop its mark.
   *
   * <p>On the exception path the value is left as it was: the method has not returned, so nothing
   * changed and releasing the guard is all that is owed.
   */
  public static class StringTrimAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This String self,
        @Advice.AllArguments Object[] args,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result == null) {
          return;
        }
        // The clean case is the overwhelming majority of trims, and it needs no offsets at all:
        // a clean receiver yields a clean result, so skip the window search (indexOf on the
        // receiver) entirely. Only a marked receiver pays for locating the window.
        if (!TaintBridge.hasAnyMark(self)) {
          return; // finally releases the guard
        }
        int length = result.length();
        int at = -1;
        if (length > 0) {
          at = self.indexOf(result);
        }
        if (at < 0) {
          // Not a plain window: whole-value fallback keeps the flow without guessing offsets.
          TaintPropagation.propagateTransform(result, self, args);
          return;
        }
        int leading = at;
        int trailing = self.length() - at - length;
        if (!TaintPropagation.propagateTrim(result, self, leading, trailing)) {
          TaintPropagation.propagateTransform(result, self, args);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code String.replace(CharSequence, CharSequence)}: the literal overload's result is the receiver
   * with each occurrence substituted, and both literals are arguments, so the mapping can be rebuilt
   * and a removed payload loses its mark while a retained one keeps its position. {@code replaceAll}
   * arrives through the same advice only when Java 9+ routed the literal call there; then the rebuild
   * fails (a regex, not a literal) and the whole-value mark stands.
   */
  public static class StringReplaceAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This String self,
        @Advice.AllArguments Object[] args,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result == null) {
          return;
        }
        boolean exact = false;
        if (args != null && args.length == 2
            && args[0] instanceof CharSequence && args[1] instanceof CharSequence) {
          exact = TaintPropagation.propagateReplaceExact(
              result, self, (CharSequence) args[0], (CharSequence) args[1]);
        }
        if (!exact) {
          TaintPropagation.propagateTransform(result, self, args);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code String.split(String)}: the literal overload's pieces can be located in the receiver, so
   * each piece keeps exactly the slice it was cut from. A regex whose result does not line up falls
   * back to whole-value inheritance for every piece, so nothing is lost.
   */
  public static class StringSplitExactAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This String self,
        @Advice.AllArguments Object[] args,
        @Advice.Return String[] result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result == null) {
          return;
        }
        String separator = args != null && args.length > 0 && args[0] instanceof String
            ? (String) args[0] : null;
        // A literal separator (no regex metacharacter) lets every piece be located, so a clean
        // piece stays clean. Anything the walk cannot line up falls back to whole-value marks.
        if (separator != null && TaintPropagation.isLiteralSeparator(separator)
            && TaintPropagation.propagateSplitLiteral(result, self, separator)) {
          return;
        }
        TaintPropagation.propagateSplit(result, self);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code String.codePoints().toArray()}: the code point array is a rebuild of the receiver, so it
   * carries the receiver's sources as a whole-array mark. Without this the array is an int[] of
   * bare numbers and {@code new String(int[])} starts from nothing.
   */
  public static class StringCodePointsAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This String self,
        @Advice.Return java.util.stream.IntStream result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null) {
          TaintPropagation.propagateWritten(result, self);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code String.lines()} / {@code String.splitAsStream()}: the stream the JDK returns walks the
   * receiver, but the split happens inside the JDK before any element exists. The stream object is
   * linked to the receiver; a terminal operation then projects the link onto the elements (see
   * {@link ReferenceStreamAdvice}).
   */
  public static class StringLinesAdvice {
    @Advice.OnMethodExit
    public static void exit(
        @Advice.This String self, @Advice.Return java.util.stream.Stream<?> result) {
      if (self == null || result == null) {
        return;
      }
      try {
        TaintPropagation.propagateLinesStream(result, self);
      } catch (Throwable ignored) {
        // a JDK class's exit path must never throw into the application
      }
    }
  }

  /**
   * Materializing terminals of a reference stream: {@code toArray}, {@code findFirst}/{@code
   * findAny}, {@code reduce}, {@code collect(Collector)}. The element produced is a window of
   * whatever the stream is linked to ({@code String.lines()}), so it inherits that value's marks.
   *
   * <p>Only these terminals are woven. An arbitrary {@code map}/{@code filter} body is application
   * code the application's own hooks cover; guessing here would mark values the pipeline
   * transformed.
   */
  public static class ReferenceStreamAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object stream,
        @Advice.Return Object result) {
      if (thrown != null || stream == null || result == null) {
        return;
      }
      try {
        if (result instanceof java.util.Optional) {
          java.util.Optional<?> optional = (java.util.Optional<?>) result;
          if (optional.isPresent()) {
            TaintPropagation.propagateStreamElement(optional.get(), stream);
          }
          return;
        }
        if (result instanceof Object[]) {
          for (Object element : (Object[]) result) {
            TaintPropagation.propagateStreamElement(element, stream);
          }
        } else if (result instanceof java.util.Collection) {
          for (Object element : (java.util.Collection<?>) result) {
            TaintPropagation.propagateStreamElement(element, stream);
          }
        } else {
          // reduce over a string accumulator: the single result is the stream's text.
          TaintPropagation.propagateStreamElement(result, stream);
        }
      } catch (Throwable ignored) {
        // see above
      }
    }
  }

  /**
   * {@link java.util.stream.IntPipeline#toArray()} for a stream that came out of a string (via
   * {@code String.codePoints()} / {@code String.chars()}): the array inherits the stream's marks.
   * The stream is the carrier because the pipeline's elements are primitives with no identity.
   */
  public static class IntStreamToArrayAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object stream,
        @Advice.Return int[] result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null) {
          TaintPropagation.propagateCodePoints(result, stream);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code StringBuilder.appendCodePoint(int)}: the code point is a registered primitive, and its
   * rendered text inherits the registration.
   */
  public static class CodePointAppendAdvice {
    @Advice.OnMethodEnter
    public static int enter(@Advice.This CharSequence builder) {
      return TaintBridge.tryEnter() ? builder.length() : Integer.MIN_VALUE;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This CharSequence builder,
        @Advice.Argument(0) int codePoint,
        @Advice.Enter int offset) {
      if (thrown != null) {
        TaintBridge.release(offset != Integer.MIN_VALUE);
        return;
      }
      if (offset == Integer.MIN_VALUE) {
        return;
      }
      try {
        if (TaintPropagation.isTaintedNumber(Integer.valueOf(codePoint))) {
          TaintPropagation.propagateAppendRendered(builder, codePoint, offset);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code Base64.Encoder.encode*} / {@code Base64.Decoder.decode*}: the result is the input
   * rebuilt in another alphabet, and it is attacker data again the moment it is decoded. Both
   * directions therefore inherit every source of the value they were handed, as a whole value.
   *
   * <p>Why whole-value: the mapping from one alphabet to the other is not a character window, so a
   * slice rebuilt by offset would point at the wrong bytes. Over-marking is the only safe answer:
   * the decoded payload is exactly what reaches the sink.
   *
   * <p>Entry takes every Object argument and exit stamps the result with it, which covers
   * {@code encodeToString}, {@code encode(byte[])}, {@code decode(String)}, {@code decode(byte[])}
   * and the MIME/URL variants in one advice.
   */
  public static class Base64TransformAdvice {
    @Advice.OnMethodEnter
    public static boolean enter(@Advice.AllArguments Object[] args) {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.AllArguments Object[] args,
        @Advice.Return Object result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result == null) {
          return;
        }
        if (result instanceof CharSequence) {
          TaintPropagation.propagateTransform((CharSequence) result, args);
        } else {
          // A decoded byte[] is not a CharSequence; it is the payload itself, so the object-level
          // mark is what carries the flow into the String built from it later.
          if (args != null) {
            for (Object arg : args) {
              TaintPropagation.propagate(arg, result);
            }
          }
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code URLDecoder.decode(String, String)}: percent- and plus-decoding re-exposes attacker data,
   * so the decoded text inherits the source's marks as a whole value.
   *
   * <p>{@code URLEncoder.encode} is deliberately NOT hooked: encoding is a sanitiser, and marking
   * its output would report every safely-encoded value. A product that wants encoded output treated
   * as tainted should use {@code TaintSanitizerInterceptor}'s tag path instead.
   */
  public static class UrlDecodeAdvice {
    @Advice.OnMethodEnter
    public static boolean enter(@Advice.AllArguments Object[] args) {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.AllArguments Object[] args,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active || result == null) {
        return;
      }
      try {
        TaintPropagation.propagateTransform(result, args);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code Integer.parseInt(String)} / {@code Long.parseLong(String)} / the radix overloads: the
   * boxed result's value is registered as request data for this request, so the flow survives the
   * primitive conversion, the re-rendering and the later string concatenation. The primitive
   * overloads ({@code parseInt(String, int)}) take a String first as well.
   */
  public static class NumberParseAdvice {
    @Advice.OnMethodEnter
    public static boolean enter(@Advice.AllArguments Object[] args) {
      boolean active = TaintBridge.tryEnter();
      if (!active) {
        return false;
      }
      try {
        if (args != null && args.length > 0 && args[0] instanceof CharSequence) {
          TaintPropagation.propagateParsedNumber(args[0]);
        }
      } finally {
        TaintBridge.leave();
      }
      return true;
    }
  }

  /**
   * {@code Integer.valueOf(String)} / {@code Long.valueOf(String)} / {@code Double.valueOf(String)}
   * and the other boxed parsers: the box is a fresh identity and the number registry keeps its
   * value, so this is the same propagation as {@link NumberParseAdvice}.
   */
  public static class NumberValueOfAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.AllArguments Object[] args,
        @Advice.Return java.util.stream.IntStream result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null && args != null && args.length > 0
            && args[0] instanceof CharSequence) {
          TaintPropagation.propagateNumber(result, args[0]);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code String.valueOf(int|long|char|boolean|float|double)}: the boxed argument's number
   * registration is rendered into the result, so a number that came from the request keeps its
   * origin in its textual form. The object overload already goes through
   * {@link TaintPropagation#propagateTransform}.
   */
  public static class StringValueOfPrimitiveAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.AllArguments Object[] args,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null && args != null && args.length > 0) {
          TaintPropagation.propagateRendered(result, args);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code String.replaceAll(String, String)} / {@code replaceFirst}: the pattern is a literal in
   * the call the accuracy items use, so the receiver's text can be walked the same way
   * {@code replace} is. When the pattern is a real regex the walk does not line up and the
   * whole-value mark stands.
   */
  /**
   * {@code java.util.regex.Pattern.matcher(CharSequence)}: records the input for the replace
   * advice, which cannot read it back (the matcher's accessor is Java 9+).
   */
  public static class PatternMatcherAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.AllArguments Object[] args,
        @Advice.Return Object result) {
      if (thrown != null || result == null || args == null || args.length == 0 || args[0] == null) {
        return;
      }
      try {
        TaintPropagation.rememberMatcherInput(result, args[0]);
      } catch (Throwable ignored) {
        // Recording the input is an optimisation for the replace hook; never fail the call.
      }
    }
  }

  /**
   * {@code java.util.regex.Matcher.replaceAll}/{@code replaceFirst}: the result is the matcher's
   * own input with the matches rewritten, so the flow comes from {@code input()}, not from an
   * argument.
   *
   * <p>This is the hop Scala's {@code Regex.replaceAllIn(CharSequence, String)} is: it is
   * {@code pattern.matcher(in).replaceAll(repl)} and nothing else. The same shape appears in
   * Kotlin's {@code Regex.replace} and in Java's own {@code Pattern.matcher(x).replaceAll}. The
   * String-form hook could not see any of them, which is why a value scrubbed through a regex
   * reached the sink clean.
   */
  public static class MatcherReplaceAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This java.util.regex.Matcher self,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result == null || self == null) {
          return;
        }
        // The result offsets cannot be mapped back onto the input (a regex rewrite changes
        // lengths arbitrarily), so the whole result inherits the input's sources.
        Object input = TaintPropagation.inputOfMatcher(self);
        if (input != null) {
          TaintPropagation.propagateTransform(result, input);
        }
      } catch (Throwable ignored) {
        // A matcher's replace must never change the application's answer.
      } finally {
        TaintBridge.leave();
      }
    }
  }

  public static class StringReplaceAllAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This String self,
        @Advice.AllArguments Object[] args,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result == null) {
          return;
        }
        boolean exact = false;
        if (args != null && args.length == 2
            && args[0] instanceof String && args[1] instanceof String
            && TaintPropagation.isLiteralSeparator((String) args[0])) {
          // A literal pattern behaves exactly like String.replace; "$" and "\\" in the
          // replacement are regex syntax, so only walk when neither is present.
          String replacement = (String) args[1];
          if (replacement.indexOf('$') < 0 && replacement.indexOf('\\') < 0) {
            exact = TaintPropagation.propagateReplaceExact(
                result, self, (CharSequence) args[0], replacement);
          }
        }
        if (!exact) {
          TaintPropagation.propagateTransform(result, self, args);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code String.intern()}: the return value is the canonical pool instance, which is shared
   * process-wide. The origin is recorded beside that identity for the current request only and
   * never written on it; see {@link TaintBridge#propagateIntern}.
   */
  public static class StringInternAdvice {
    @Advice.OnMethodExit
    public static void exit(@Advice.This String self, @Advice.Return String result) {
      if (self == null || result == null || self == result) {
        return;
      }
      try {
        TaintBridge.propagateIntern(result, self);
      } catch (Throwable ignored) {
        // interning must never fail the call
      }
    }
  }

  /**
   * The constructor of a byte-stream carrier ({@code ByteArrayInputStream}, {@code GZIPInputStream},
   * {@code ByteArrayOutputStream}, …): the stream is linked to the data it was built on, so a read
   * from it (or a write to it) stamps the bytes it carries.
   */
  public static class ByteArrayStreamConstructorAdvice {
    @Advice.OnMethodExit
    public static void exit(@Advice.This Object self, @Advice.AllArguments Object[] args) {
      if (self == null || args == null || args.length == 0) {
        return;
      }
      for (Object argument : args) {
        if (argument instanceof byte[]) {
          try {
            TaintPropagation.propagateVia(self, argument);
          } catch (Throwable ignored) {
            // a stream constructor must never fail because of taint bookkeeping
          }
          return;
        }
      }
    }
  }

  /**
   * A filter or decorator stream over another stream ({@code new GZIPInputStream(in)}, {@code new
   * GZIPOutputStream(out)}, {@code new DataOutputStream(out)}): the wrapper re-exports the wrapped
   * stream, so a read/write through the wrapper sees what the inner stream carried.
   */
  public static class WrapStreamConstructorAdvice {
    @Advice.OnMethodExit
    public static void exit(@Advice.This Object self, @Advice.AllArguments Object[] args) {
      if (self == null || args == null || args.length == 0) {
        return;
      }
      for (Object argument : args) {
        if (argument instanceof java.io.InputStream || argument instanceof java.io.OutputStream
            || argument instanceof java.io.Reader) {
          try {
            TaintPropagation.propagateStreamOf(self, argument);
          } catch (Throwable ignored) {
            // see above
          }
          return;
        }
      }
    }
  }

  /**
   * {@code ByteArrayOutputStream.write(byte[], int, int)}: the buffer now holds the bytes it was
   * given, so compressed or decompressed request data reaches it. Whole-array marks suffice — the
   * buffer is a carrier, not a user-visible value.
   */
  public static class ByteArrayOutputStreamWriteAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.Argument(0) byte[] data,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (data != null) {
          TaintPropagation.propagateWritten(self, data);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code ByteArrayOutputStream.toByteArray()}: the array is the buffer's bytes, and its length is
   * only known at read time (the buffer grows), so the link is recorded rather than an interval.
   */
  public static class ByteArrayOutputStreamToArrayAdvice {
    @Advice.OnMethodExit
    public static void exit(@Advice.This Object self, @Advice.Return byte[] result) {
      if (self == null || result == null) {
        return;
      }
      try {
        TaintPropagation.propagateVia(result, self);
      } catch (Throwable ignored) {
        // see above
      }
    }
  }

  /**
   * {@code ByteArrayOutputStream.toString(...)}: the decoded text is the buffer's bytes rebuilt as
   * a string, so the buffer's marks are projected onto the whole text.
   */
  public static class ByteArrayOutputStreamToStringAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null) {
          TaintPropagation.propagateTransform(result, self);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code InputStream.read(byte[], int, int)} on a linked stream: the bytes the caller now holds
   * carry the stream's marks over the window that was filled.
   */
  public static class StreamReadAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.Argument(0) byte[] buffer,
        @Advice.Argument(1) int offset,
        @Advice.Return int count,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (buffer == null || count <= 0) {
          return;
        }
        TaintPropagation.propagateArrayCopy(buffer, self, 0, count);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code OutputStream.write(byte[])} / {@code write(byte[], int, int)} on a buffered or filter
   * stream: the bytes are attacker data when the array (or the stream it was copied from) is,
   * and the wrapped stream the bytes land in must carry the origin so a later read resolves it.
   */
  public static class StreamWriteAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.AllArguments Object[] args,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (self == null || args == null || args.length == 0) {
          return;
        }
        for (Object argument : args) {
          if (argument instanceof byte[]) {
            TaintPropagation.propagateWritten(self, argument);
            return;
          }
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code InputStream.read(byte[])}: the single-argument form fills the whole array and returns the
   * count, so the copied window is {@code [0, count)}. Same shape as
   * {@link StreamReadAdvice}, kept separate because its argument layout differs.
   */
  public static class StreamReadArrayAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.Argument(0) byte[] buffer,
        @Advice.Return int count,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (buffer == null || count <= 0) {
          return;
        }
        TaintPropagation.propagateArrayCopy(buffer, self, 0, count);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code java.util.Scanner.next/nextLine/nextInt/null} (and friends): the token is a substring of
   * the source the scanner was built over. The source is read through the scanner's private field
   * (the JDK constructor cannot be woven), and the token inherits its marks whole.
   */
  public static class ScannerReadAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.Return Object result) {
      if (thrown != null || self == null || result == null) {
        return;
      }
      try {
        // The scanner is linked to the source it was built over by the constructor hook
        // (TaintFoldTransformer), so it resolves that origin through its own via chain without a
        // field reflection the module system would refuse.
        TaintPropagation.propagateSourceOf(result, self);
      } catch (Throwable ignored) {
        // a rewritten call site must never change what the application observed
      }
    }
  }

  /**
   * {@code java.util.Properties.load(Reader|InputStream)}: the properties table now holds the
   * attacker's text, and a later {@code getProperty} reads it back out. Whole-value is the honest
   * projection (the parser decides how the text splits into keys/values), so the table inherits
   * the source and the read inherits the table.
   */
  public static class PropertiesLoadAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.Argument(0) Object source) {
      if (thrown != null || self == null || source == null) {
        return;
      }
      try {
        // The reader is linked to the text it was built over by the constructor hook
        // (TaintFoldTransformer), so marking the table from the reader resolves the origin through
        // that chain — no private-field reflection the module system would refuse.
        TaintPropagation.propagateWritten(self, source);
      } catch (Throwable ignored) {
        // a rewritten call site must never change what the application observed
      }
    }
  }

  /**
   * {@code java.util.Properties.getProperty(String)}, {@code get(...)}, {@code stringPropertyNames()}:
   * a read from a table that was filled from attacker data inherits the table's sources.
   */
  public static class PropertiesGetPropertyAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.Return Object result) {
      if (thrown != null || self == null || result == null) {
        return;
      }
      try {
        TaintPropagation.propagateSourceOf(result, self);
      } catch (Throwable ignored) {
        // a rewritten call site must never change what the application observed
      }
    }
  }

  /**
   * {@code String.length()} / {@code CharSequence.length()}: the length is attacker-derived when
   * the receiver is tainted, but it is bits, so it only survives when registered. See
   * {@link TaintPropagation#propagateLength}.
   */
  public static class StringLengthAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.Return int result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active || self == null) {
        return;
      }
      try {
        TaintPropagation.propagateLength(result, self);
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code BufferedReader.readLine()} / {@code DataInputStream.readUTF()}: a fresh String the
   * reader built by decoding the bytes it read out of its own stream. No window of the value can
   * be mapped onto the receiver (the reader owns the decode), so the line inherits the reader's
   * marks as a whole value. The reader's marks came from the wrapping-stream link at construction,
   * which is the read half of "a stream carries what was written to it".
   */
  public static class ReaderReadAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null && self != null) {
          TaintPropagation.propagateTransform(result, self);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code Character.toString(char)} / {@code Boolean.toString(boolean)} / {@code Long.toString(long)}
   * and the wrappers that delegate to {@code String.valueOf}: the argument's registration is
   * rendered.
   */
  public static class WrapperToStringAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.AllArguments Object[] args,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null && args != null && args.length > 0) {
          TaintPropagation.propagateRendered(result, args);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code CharBuffer.wrap(CharSequence)} / {@code ByteBuffer.wrap(byte[])}: the buffer is a view
   * over attacker data, so it re-exports the source. A codec that later consumes the buffer
   * resolves its marks through this link even though no byte was copied yet.
   */
  public static class BufferWrapAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.Argument(0) Object source,
        @Advice.Return Object result) {
      if (thrown != null || source == null || result == null) {
        return;
      }
      try {
        TaintPropagation.propagateBufferOf(result, source);
      } catch (Throwable ignored) {
        // a rewritten call site must never change what the application observed
      }
    }
  }

  /**
   * {@code CharsetEncoder.encode(CharBuffer)} / {@code CharsetDecoder.decode(ByteBuffer)} (and the
   * convenience {@code Charset.encode}/{@code decode} that delegate here): the buffer the codec
   * answers with holds the bytes/chars of the value it consumed. No character window maps onto a
   * byte window, so the buffer inherits the argument's marks through a via link resolved when the
   * buffer's content is read.
   */
  public static class CharsetCodecAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.AllArguments Object[] args,
        @Advice.Return Object result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result == null || args == null || args.length == 0) {
          return;
        }
        Object source = null;
        for (Object argument : args) {
          if (argument instanceof java.nio.Buffer || argument instanceof CharSequence
              || argument instanceof byte[]) {
            source = argument;
            break;
          }
        }
        if (source != null) {
          TaintPropagation.propagateBufferOf(result, source);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code ByteBuffer.get(byte[])} / {@code CharBuffer.get(char[])}: the caller owns an array now
   * and reads the buffer's content out of it. The array inherits the buffer's via link, so a
   * decode-then-get round trip keeps the flow.
   */
  public static class BufferGetAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.Argument(0) Object array,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (array instanceof byte[] || array instanceof char[]) {
          TaintPropagation.propagateBufferOf(array, self);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code CharBuffer.toString()}: the buffer's text is the decoded attacker value, rendered as a
   * string. Whole-value (the decoder owns the character mapping).
   */
  public static class CharBufferToStringAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null) {
          TaintPropagation.propagateDeserialized(result, self);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * A reader built over attacker data: {@code StringReader(String)}, {@code InputStreamReader(InputStream)}
   * (and its charset overloads), {@code BufferedReader(Reader)}. The reader re-exports the source
   * so a later read yields it.
   */
  public static class ReaderConstructorAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.AllArguments Object[] args,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (self == null || args == null) {
          return;
        }
        for (Object argument : args) {
          if (argument instanceof CharSequence || argument instanceof byte[]
              || argument instanceof java.io.InputStream || argument instanceof java.io.Reader) {
            TaintPropagation.propagateReaderOf(self, argument);
            return;
          }
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * A writer built over a carrier: {@code StringWriter()}, {@code OutputStreamWriter(OutputStream)},
   * {@code BufferedWriter(Writer)}. The carrier is what the writer's text lands in; the writer
   * remembers it so {@code write(...)} can stamp it.
   */
  public static class WriterConstructorAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.AllArguments Object[] args,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (self == null || args == null) {
          return;
        }
        for (Object argument : args) {
          if (argument instanceof java.io.OutputStream || argument instanceof java.io.Writer
              || argument instanceof CharSequence) {
            TaintPropagation.propagateWriterOf(self, argument);
            return;
          }
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code Reader.read(char[], int, int)} / {@code Reader.read(char[])}: the caller's array now
   * holds the reader's text. Whole-value, because the reader owns the decoding.
   */
  public static class ReaderReadIntoAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.Argument(0) char[] buffer,
        @Advice.Return int count,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (buffer != null && count > 0) {
          TaintPropagation.propagateReaderRead(buffer, self);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code Reader.read()} returning a single char, or {@code BufferedReader.readLine()} returning
   * a String: the value is the reader's content rendered out.
   */
  public static class ReaderReadValueAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null) {
          TaintPropagation.propagateReaderRead(result, self);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code Writer.write(String|char[])}: the text lands in the writer's carrier.
   */
  public static class WriterWriteAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.AllArguments Object[] args,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (self != null && args != null) {
          for (Object argument : args) {
            if (argument instanceof CharSequence || argument instanceof char[]) {
              TaintPropagation.propagateWriterWrite(self, argument);
              return;
            }
          }
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code StringWriter.toString()}: the writer's body is the text written through it (a prefix
   * may precede the attacker's value), so the whole body inherits the carrier's marks.
   */
  public static class WriterToStringAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.Return String result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null) {
          TaintPropagation.propagateDeserialized(result, self);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code ObjectOutputStream.writeObject(value)}: the stream now carries the value's data. A
   * round trip reads it back through an {@code ObjectInputStream} over the same bytes, so the
   * link is recorded on the stream and resolved by the read.
   */
  public static class ObjectSerializeAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.Argument(0) Object value,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (value != null) {
          TaintPropagation.propagateSerialized(self, value);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }

  /**
   * {@code ObjectInputStream.readObject()} (and {@code readUnshared}): the object is rebuilt from
   * the stream's bytes, which are attacker data when the value written was. Whole-value (the
   * object graph's fields do not exist in the stream as windows).
   */
  public static class ObjectDeserializeAdvice {
    @Advice.OnMethodEnter
    public static boolean enter() {
      return TaintBridge.tryEnter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Thrown Throwable thrown,
        @Advice.This Object self,
        @Advice.Return Object result,
        @Advice.Enter boolean active) {
      if (thrown != null) {
        TaintBridge.release(active);
        return;
      }
      if (!active) {
        return;
      }
      try {
        if (result != null) {
          TaintPropagation.propagateDeserialized(result, self);
        }
      } finally {
        TaintBridge.leave();
      }
    }
  }
}

