package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Introduction (mixin): a class gains an interface as it is defined and gets delegating methods.
 *
 * <p>The weaver's shape decisions are asserted on the emitted bytecode: which interfaces were
 * added, which delegating methods appeared, and that an interface or an abstract class is left
 * alone. The delegate runtime itself is tested in core; this pins the rewrite.
 */
class IntroductionWeaverTest {

  /** An interface whose primitive, wide and void methods force every box/unbox path. */
  public interface Contract {
    int anInt(int value);

    long aLong(long value);

    double aDouble(double value);

    boolean aBoolean(boolean value);

    byte aByte(byte value);

    char aChar(char value);

    short aShort(short value);

    float aFloat(float value);

    String aString(String value);

    void aVoid();
  }

  private static byte[] classBytes(Class<?> type) throws Exception {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in =
        IntroductionWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
      assertNotNull(in, "class bytes on the classpath: " + resource);
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return out.toByteArray();
    }
  }

  private static Summary summarise(byte[] bytes) {
    final Summary summary = new Summary();
    new ClassReader(bytes).accept(
        new ClassVisitor(Opcodes.ASM9) {
          @Override
          public void visit(
              int version, int access, String name, String signature, String superName,
              String[] interfaces) {
            summary.accessible = (access & Opcodes.ACC_ABSTRACT) == 0
                && (access & Opcodes.ACC_INTERFACE) == 0;
            summary.interfaces = interfaces == null ? new String[0] : interfaces.clone();
          }

          @Override
          public MethodVisitor visitMethod(
              int access, String name, String descriptor, String signature, String[] exceptions) {
            summary.methods.add(name + descriptor);
            return null;
          }
        },
        ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    return summary;
  }

  private static final class Summary {
    boolean accessible;
    String[] interfaces;
    final List<String> methods = new java.util.ArrayList<>();
  }

  @Test
  void aConcreteClassGainsTheInterfaceAndOneDelegatingMethodPerInterfaceMethod() throws Exception {
    byte[] woven =
        IntroductionWeaver.introduce(
            classBytes(PlainHost.class),
            Collections.singletonList(new IntroductionWeaver.Plan(Contract.class)));
    Summary summary = summarise(woven);

    assertTrue(contains(summary.interfaces, "com/github/cc11001100/weavergirl/weave/"
        + "IntroductionWeaverTest$Contract"), "the interface is added: " + summary.interfaces);
    // Every Contract method must now exist on the class as a public delegating method.
    assertTrue(summary.methods.contains("anInt(I)I"));
    assertTrue(summary.methods.contains("aLong(J)J"));
    assertTrue(summary.methods.contains("aDouble(D)D"));
    assertTrue(summary.methods.contains("aBoolean(Z)Z"));
    assertTrue(summary.methods.contains("aByte(B)B"));
    assertTrue(summary.methods.contains("aChar(C)C"));
    assertTrue(summary.methods.contains("aShort(S)S"));
    assertTrue(summary.methods.contains("aFloat(F)F"));
    assertTrue(summary.methods.contains("aString(Ljava/lang/String;)Ljava/lang/String;"));
    assertTrue(summary.methods.contains("aVoid()V"));
  }

  @Test
  void anInterfaceIsLeftAlone() throws Exception {
    byte[] original = classBytes(Contract.class);
    byte[] woven =
        IntroductionWeaver.introduce(
            original,
            Collections.singletonList(new IntroductionWeaver.Plan(Contract.class)));
    assertArrayEquals(original, woven, "an interface cannot be given a delegating body");
  }

  @Test
  void anExistingMethodIsNotOverwrittenByADelegatingOne() throws Exception {
    byte[] woven =
        IntroductionWeaver.introduce(
            classBytes(AlreadyDeclares.class),
            Collections.singletonList(new IntroductionWeaver.Plan(Contract.class)));
    Summary summary = summarise(woven);
    // The class already declared anInt; the delegating version must not replace it, so it appears
    // exactly once.
    long occurrences = summary.methods.stream().filter(m -> m.equals("anInt(I)I")).count();
    assertEquals(1, occurrences, "the existing implementation takes precedence");
    // The methods it did not declare are still added.
    assertTrue(summary.methods.contains("aLong(J)J"));
  }

  @Test
  void anEmptyPlanReturnsTheOriginalBytes() throws Exception {
    byte[] original = classBytes(PlainHost.class);
    assertArrayEquals(original,
        IntroductionWeaver.introduce(original, null));
    assertArrayEquals(original,
        IntroductionWeaver.introduce(original, Collections.<IntroductionWeaver.Plan>emptyList()));
  }

  @Test
  void anInterfaceAlreadyPresentIsNotAddedTwice() throws Exception {
    byte[] woven =
        IntroductionWeaver.introduce(
            classBytes(AlreadyImplements.class),
            Collections.singletonList(new IntroductionWeaver.Plan(Contract.class)));
    Summary summary = summarise(woven);
    long count = 0;
    for (String itf : summary.interfaces) {
      if (itf.endsWith("IntroductionWeaverTest$Contract")) {
        count++;
      }
    }
    assertEquals(1, count, "the interface appears once: " + summary.interfaces);
  }

  private static boolean contains(String[] array, String value) {
    for (String element : array) {
      if (element.equals(value)) {
        return true;
      }
    }
    return false;
  }

  /** A concrete class with no Contract methods. */
  public static class PlainHost {
    public String own() {
      return "own";
    }
  }

  /** A class that already implements anInt itself. */
  public static class AlreadyDeclares {
    public int anInt(int value) {
      return value + 1;
    }
  }

  /** A class that already lists the Contract interface. */
  public static class AlreadyImplements implements Contract {
    @Override public int anInt(int value) { return value; }
    @Override public long aLong(long value) { return value; }
    @Override public double aDouble(double value) { return value; }
    @Override public boolean aBoolean(boolean value) { return value; }
    @Override public byte aByte(byte value) { return value; }
    @Override public char aChar(char value) { return value; }
    @Override public short aShort(short value) { return value; }
    @Override public float aFloat(float value) { return value; }
    @Override public String aString(String value) { return value; }
    @Override public void aVoid() {}
  }
}
