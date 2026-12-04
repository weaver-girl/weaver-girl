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
          TaintPropagation.propagateTransform((CharSequence) self, new Object[] {args[0]});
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
      return TaintBridge.suppressProcessStart;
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
      return TaintBridge.suppressProcessStart;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit() {
      TaintBridge.endExecObservation();
    }
  }
}
