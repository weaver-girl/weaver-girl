package com.github.cc11001100.weavergirl.core.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.taint.Taint;
import com.github.cc11001100.weavergirl.api.taint.TaintBridge;
import com.github.cc11001100.weavergirl.api.taint.TaintPropagation;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import javax.tools.JavaCompiler;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The long shift is the one long-shaped operator whose second operand is an int. The transformer
 * used to park both operands as longs, which claims two slots for the shift count and leaves a
 * {@code long_2nd} on the stack where the verifier expects a {@code long} — every method doing
 * {@code (long) x << n} failed class loading with {@code VerifyError}.
 *
 * <p>These tests compile a probe class, run it through the transformer, define the rewritten bytes
 * in a fresh loader (which runs the verifier) and execute it. A regression in the template shows
 * up as a {@code VerifyError} at {@code defineClass}, not as a wrong number.
 */
class DerivedArithmeticShiftTest {

  private static final String PROBE_SOURCE =
      "public final class ShiftProbe {\n"
          + "  public static long shl(int length) {\n"
          + "    return ((long) length) << 32;\n"
          + "  }\n"
          + "  public static long shr(long value, int count) {\n"
          + "    return value >> count;\n"
          + "  }\n"
          + "  public static long ushr(long value, int count) {\n"
          + "    return value >>> count;\n"
          + "  }\n"
          + "  public static long plainShift(int value) {\n"
          + "    return ((long) value) << 1;\n"
          + "  }\n"
          + "}\n";

  @AfterEach
  void tearDown() {
    Taint.closeScope();
  }

  @Test
  void longShiftsVerifyAndReturnTheUnwovenResult() throws Exception {
    Class<?> woven = define(transform(compile()));
    assertEquals(12884901888L, woven.getMethod("shl", int.class).invoke(null, 3));
    assertEquals(8L, woven.getMethod("shr", long.class, int.class).invoke(null, 32L, 2));
    assertEquals(4L, woven.getMethod("ushr", long.class, int.class).invoke(null, 32L, 3));
    assertEquals(6L, woven.getMethod("plainShift", int.class).invoke(null, 3));
  }

  @Test
  void aShiftOfADerivedCountRegistersTheResultAsDerived() throws Exception {
    // Mark 7 as derived without going through length advice: the weaver's job here is only to
    // hand the operands and the result to propagateDerived.
    Taint.openScope();
    TaintBridge.tagNumber(7L, java.util.Collections.singletonList("http.parameter:n"));
    Class<?> woven = define(transform(compile()));
    long result = (Long) woven.getMethod("shl", int.class).invoke(null, 7);
    ArrayList<TaintBridge.Range> ranges =
        TaintPropagation.derivedRanges(Long.valueOf(result));
    assertNotNull(ranges, "the woven shift must register its result");
    assertFalse(ranges.isEmpty(), "the derived count must reach the result");
    assertEquals(7L << 32, result);
  }

  @Test
  void aShiftOfAConstantDoesNotRegisterAnything() throws Exception {
    Taint.openScope();
    Class<?> woven = define(transform(compile()));
    long result = (Long) woven.getMethod("shl", int.class).invoke(null, 3);
    ArrayList<TaintBridge.Range> ranges =
        TaintPropagation.derivedRanges(Long.valueOf(result));
    assertTrue(ranges == null || ranges.isEmpty(), "a constant must not become derived");
  }

  private static byte[] compile() throws Exception {
    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    assertNotNull(compiler, "tests run on a JDK");
    Path out = Files.createTempDirectory("derived-shift-probe");
    StringWriter errors = new StringWriter();
    javax.tools.StandardJavaFileManager manager =
        compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8);
    try {
      boolean ok =
          compiler
              .getTask(errors, manager, null,
                  Arrays.asList("-d", out.toString(), "-classpath",
                      System.getProperty("java.class.path")),
                  null, Arrays.asList(new SourceFile("ShiftProbe", PROBE_SOURCE)))
              .call();
      assertTrue(ok, "probe must compile: " + errors);
      return Files.readAllBytes(out.resolve("ShiftProbe.class"));
    } finally {
      manager.close();
    }
  }

  private static byte[] transform(byte[] original) {
    byte[] rewritten =
        new DerivedArithmeticTransformer(true)
            .transform(null, "ShiftProbe", null, null, original);
    assertNotNull(rewritten, "a class with long shifts is rewritten");
    return rewritten;
  }

  private static Class<?> define(byte[] bytes) {
    return new ProbeLoader().define("ShiftProbe", bytes);
  }

  /** In-memory source so the probe needs no file on disk. */
  private static final class SourceFile extends SimpleJavaFileObject {
    private final String source;

    SourceFile(String name, String source) {
      super(URI.create("string:///" + name + ".java"), Kind.SOURCE);
      this.source = source;
    }

    @Override
    public CharSequence getCharContent(boolean ignoreEncodingErrors) {
      return source;
    }
  }

  /** Parent is the test loader, so TaintBridge/TaintPropagation resolve. */
  private static final class ProbeLoader extends ClassLoader {
    ProbeLoader() {
      super(DerivedArithmeticShiftTest.class.getClassLoader());
    }

    Class<?> define(String name, byte[] bytes) {
      return defineClass(name, bytes, 0, bytes.length);
    }
  }
}
