package com.github.cc11001100.weavergirl.agent.classloader;

import static org.junit.jupiter.api.Assertions.*;

import java.io.DataInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The bridge closure must stay closed: every {@code weavergirl.*} class a ByteBuddy advice
 * references at runtime has to resolve parent-first (one Class object shared with the isolated
 * engine), or the advice silently reads a different copy.
 *
 * <p>This reads the constant pool of each advice class file and checks every class reference
 * against {@link AgentClassLoader#isParentFirst(String)}. A new reference that is not parent-first
 * fails here instead of failing silently in production on some target class.
 */
class AdviceBridgeClosureTest {

  /**
   * Empty by design: every class an advice references must now resolve parent-first. The one
   * former exception, {@code core.context.MdcInjector}, moves to parent-first too now that its
   * state lives in the parent-first {@code api.context.MdcAvailability}. Add an entry here only
   * with a written reason that the class is stateless across loaders.
   */
  private static final Set<String> CHILD_FIRST_EXCEPTIONS = new HashSet<>();

  /** Advice classes are in the core module; this test lives in agent, which depends on core. */
  private static final String[] ADVICE_CLASSES = {
    "com.github.cc11001100.weavergirl.core.InterceptAdvice",
    "com.github.cc11001100.weavergirl.core.ConstructorAdvice",
    "com.github.cc11001100.weavergirl.core.FieldAdvice",
    "com.github.cc11001100.weavergirl.core.CatchAdvice",
    "com.github.cc11001100.weavergirl.core.StaticInitAdvice",
    "com.github.cc11001100.weavergirl.core.AsyncArgumentAdvice"
  };

  @Test
  void everyAdviceReferenceResolvesParentFirstOrIsAWhitelistedChildFirstException() throws Exception {
    List<String> violations = new ArrayList<>();
    for (String advice : ADVICE_CLASSES) {
      for (String ref : classReferences(advice)) {
        if (!ref.startsWith("com.github.cc11001100.weavergirl.")) {
          continue;
        }
        // The advice class itself (and its nested types) is inlined into the target, so it is
        // loaded on the target's loader by design -- not a bridge reference.
        if (ref.equals(advice) || ref.startsWith(advice + "$")) {
          continue;
        }
        if (AgentClassLoader.isParentFirst(ref) || CHILD_FIRST_EXCEPTIONS.contains(ref)) {
          continue;
        }
        violations.add(advice + " -> " + ref);
      }
    }
    assertTrue(violations.isEmpty(),
        "advice references a non-parent-first class (add it to PARENT_FIRST_* or CHILD_FIRST_EXCEPTIONS "
            + "with a reason): " + violations);
  }

  /**
   * The instruction-level weavers emit one {@code invokestatic} whose owner is a landing point,
   * and that call resolves through the target's loader. A plugin registers its probe through the
   * isolated loader's copy of the same class. Two copies means the plugin's registration lands in
   * an array the woven call never reads, and the probe silently receives nothing — the same
   * failure the introduction store had, in the opposite direction.
   *
   * <p>This walks the weavers' emitted hook owners and asserts each is parent-first, so a future
   * landing point cannot be added without deciding where it lives.
   */
  @Test
  void everyInstructionHookLandingPointResolvesParentFirst() {
    String[] landingPoints = {
      "com.github.cc11001100.weavergirl.core.transformer.InstructionProbeHooks",
      "com.github.cc11001100.weavergirl.core.transformer.SinkSensorHooks",
      "com.github.cc11001100.weavergirl.core.transformer.ClassDependencyHooks",
      "com.github.cc11001100.weavergirl.core.transformer.FieldAccessHooks",
    };
    List<String> violations = new ArrayList<>();
    for (String landingPoint : landingPoints) {
      if (!AgentClassLoader.isParentFirst(landingPoint)) {
        violations.add(landingPoint);
      }
    }
    assertTrue(
        violations.isEmpty(),
        "a woven hook landing point must resolve parent-first, or the plugin's registration is "
            + "lost to a second copy: " + violations);
  }

  @Test
  void theMdcStateLivesInTheParentFirstApiFacade() throws Exception {
    // The advice reaches MDC through core.context.MdcInjector (parent-first), whose probe result
    // and reflection handles live in api.context.MdcAvailability. Assert the latter is the type
    // that actually holds the mutable cache, and that MdcInjector no longer has one of its own.
    Class<?> mdc = Class.forName("com.github.cc11001100.weavergirl.core.context.MdcInjector");
    for (java.lang.reflect.Field f : mdc.getDeclaredFields()) {
      if (java.lang.reflect.Modifier.isStatic(f.getModifiers())
          && !java.lang.reflect.Modifier.isFinal(f.getModifiers())) {
        fail("MdcInjector still has mutable static state (" + f.getName()
            + "); it must delegate to api.context.MdcAvailability so the advice and the engine share one copy");
      }
    }
    assertTrue(AgentClassLoader.isParentFirst("com.github.cc11001100.weavergirl.api.context.MdcAvailability"));
  }

  /** Every CONSTANT_Class name in the class file's constant pool. */
  private static List<String> classReferences(String className) throws Exception {
    String resource = className.replace('.', '/') + ".class";
    try (InputStream in = AdviceBridgeClosureTest.class.getClassLoader().getResourceAsStream(resource)) {
      assertNotNull(in, "advice class not found on the test classpath: " + className);
      return readClassConstantPool(new DataInputStream(in));
    }
  }

  private static List<String> readClassConstantPool(DataInputStream in) throws Exception {
    assertTrue(in.readInt() == 0xCAFEBABE, "not a class file");
    in.readUnsignedShort(); // minor
    in.readUnsignedShort(); // major
    int count = in.readUnsignedShort();
    int[] tags = new int[count];
    List<String> classNames = new ArrayList<>();
    // UTF8 entries are needed to resolve Class entries (which index a UTF8 name).
    String[] utf8 = new String[count];
    for (int i = 1; i < count; i++) {
      int tag = in.readUnsignedByte();
      tags[i] = tag;
      switch (tag) {
        case 1: utf8[i] = in.readUTF(); break;
        case 7: classNames.add(String.valueOf(in.readUnsignedShort())); break;
        case 8: case 16: case 19: case 20: in.readUnsignedShort(); break;
        case 15: in.readUnsignedByte(); in.readUnsignedShort(); break;
        case 3: case 4: case 9: case 10: case 11: case 12: case 17: case 18:
          in.readInt(); break;
        case 5: case 6: in.readLong(); i++; break;
        default: fail("unknown constant tag " + tag + " at " + i);
      }
    }
    List<String> result = new ArrayList<>();
    for (String idx : classNames) {
      String name = utf8[Integer.parseInt(idx)];
      if (name != null) {
        result.add(name.replace('/', '.'));
      }
    }
    return result;
  }
}
