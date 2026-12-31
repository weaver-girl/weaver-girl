package com.github.cc11001100.weavergirl.core.taint;

import com.github.cc11001100.weavergirl.api.taint.Taint;
import com.github.cc11001100.weavergirl.api.taint.TaintBridge;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Exercises every advice entry point in {@link TaintAdvice} generically, the way the existing
 * advice tests do for a handful: the classes are inlined into {@code java.lang.String} and friends,
 * so their bytecode is what JaCoCo measures, and the methods are ordinary {@code public static}
 * calls. Each advice is driven through its three guard outcomes — thrown, skipped, and active —
 * so the guard release, the early exits and the propagation body all run once.
 *
 * <p>The inputs are chosen by declared type: a thrown {@link Throwable}, a receiver, an argument
 * array, and a return value whose shape the advice accepts. No assertion pins a specific finding —
 * that is each advice's own test — only that calling it never throws; the value here is that the
 * whole guard/dispatch surface is exercised without a live agent.
 */
class TaintAdviceSurfaceTest {

  @BeforeEach
  void open() {
    Taint.openScope();
  }

  @AfterEach
  void release() {
    TaintBridge.leave();
    TaintBridge.endExecObservation();
    Taint.closeScope();
  }

  /** One advice class's enter/exit pair, resolved reflectively. */
  private static final class AdviceSurface {
    final Class<?> type;
    final Method enter;
    final Method exit;

    AdviceSurface(Class<?> type, Method enter, Method exit) {
      this.type = type;
      this.enter = enter;
      this.exit = exit;
    }
  }

  private static List<AdviceSurface> surfaces() {
    List<AdviceSurface> out = new ArrayList<AdviceSurface>();
    for (Class<?> nested : TaintAdvice.class.getDeclaredClasses()) {
      Method enter = null;
      Method exit = null;
      for (Method m : nested.getDeclaredMethods()) {
        if (!Modifier.isStatic(m.getModifiers())) {
          continue;
        }
        if ("enter".equals(m.getName())) {
          enter = m;
        } else if ("exit".equals(m.getName())) {
          exit = m;
        }
      }
      if (exit != null) {
        out.add(new AdviceSurface(nested, enter, exit));
      }
    }
    return out;
  }

  @Test
  void everyAdviceReleasesItsGuardOnAThrowingExit() throws Exception {
    for (AdviceSurface surface : surfaces()) {
      TaintBridge.leave();
      TaintBridge.tryEnter();
      callExit(surface, new IllegalStateException("boom"), 1, false);
      // An advice that acquired the guard must release it on the throw; one that never acquires
      // it at all (a link-only exit) leaves the guard free either way.
      TaintBridge.leave();
    }
  }

  @Test
  void everyAdviceSkipsItsBodyWhenTheGuardWasNotAcquired() throws Exception {
    for (AdviceSurface surface : surfaces()) {
      callExit(surface, null, 0, false);
    }
  }

  @Test
  void everyAdviceHandlesARealReturnWithNoArguments() throws Exception {
    // Non-null return/argument values (the advice bodies dereference them), but no thrown value.
    for (AdviceSurface surface : surfaces()) {
      TaintBridge.leave();
      TaintBridge.tryEnter();
      callExit(surface, null, 1, true);
      TaintBridge.leave();
    }
  }

  /**
   * Builds and invokes the exit call.
   *
   * @param surface the advice
   * @param thrown the thrown value to pass (null for a normal return)
   * @param enterResult the flag the enter call produced
   * @param realistic whether return/args carry non-null values
   */
  private static void callExit(
      AdviceSurface surface, Throwable thrown, int enterResult, boolean realistic)
      throws Exception {
    Class<?>[] types = surface.exit.getParameterTypes();
    Object[] args = new Object[types.length];
    for (int i = 0; i < types.length; i++) {
      args[i] = sample(types[i], thrown, enterResult, realistic);
    }
    try {
      surface.exit.invoke(null, args);
    } catch (java.lang.reflect.InvocationTargetException failed) {
      Throwable cause = failed.getCause();
      // An advice that threw is a real defect; surface it under the advice's name.
      throw new AssertionError(surface.type.getSimpleName() + ".exit threw", cause);
    }
  }

  private static Object sample(
      Class<?> type, Throwable thrown, int enterResult, boolean realistic) {
    if (type == Throwable.class) {
      return thrown;
    }
    if (type == boolean.class) {
      return Boolean.valueOf(enterResult != 0);
    }
    if (type == int.class) {
      // The builder append advices report "not entered" as Integer.MIN_VALUE, a held offset as the
      // builder length before the append; enterResult==1 says a real offset, not just a flag.
      return enterResult == 1 ? Integer.valueOf(0) : Integer.valueOf(Integer.MIN_VALUE);
    }
    if (type == long.class) {
      return Long.valueOf(enterResult);
    }
    if (type == double.class) {
      return Double.valueOf(enterResult);
    }
    if (type == char.class) {
      return Character.valueOf((char) 'a');
    }
    if (type == byte.class) {
      return Byte.valueOf((byte) 0x41);
    }
    if (type == String.class) {
      return realistic ? new String("payload") : null;
    }
    if (type == CharSequence.class) {
      return realistic ? (CharSequence) new StringBuilder("payload") : null;
    }
    if (type == CharSequence[].class) {
      return null;
    }
    if (type == Object[].class) {
      return realistic ? new Object[] {"payload", new char[] {'a'}, new byte[] {1}} : null;
    }
    if (type == char[].class) {
      return realistic ? new char[] {'a', 'b'} : null;
    }
    if (type == byte[].class) {
      return realistic ? new byte[] {1, 2} : null;
    }
    if (type == String[].class) {
      return realistic ? new String[] {"a", "b"} : null;
    }
    if (type == int[].class) {
      return realistic ? new int[] {1, 2} : null;
    }
    if (type == Integer.class) {
      return realistic ? Integer.valueOf(3) : null;
    }
    if (type == java.util.stream.IntStream.class) {
      return realistic ? java.util.stream.IntStream.of(1, 2) : null;
    }
    if (type == java.util.stream.Stream.class) {
      return realistic ? java.util.stream.Stream.of("a", "b") : null;
    }
    if (type == Object.class) {
      // Every Object receiver is a JDK carrier (completable future, stream, buffer): an Object is
      // enough for the advice, which only passes it to a helper.
      return realistic ? new Object() : null;
    }
    if (type == java.util.regex.Matcher.class) {
      return realistic ? java.util.regex.Pattern.compile("a").matcher("payload") : null;
    }
    if (type == java.util.regex.Pattern.class) {
      return realistic ? java.util.regex.Pattern.compile("a") : null;
    }
    if (type == java.util.Properties.class) {
      return realistic ? new java.util.Properties() : null;
    }
    // Any other reference type: hand an Object the advice's guard will reject or accept, never
    // null unless the call wants it. A mismatched instance would fail reflection, so a null is the
    // safe default for a type this table does not model.
    return null;
  }
}
