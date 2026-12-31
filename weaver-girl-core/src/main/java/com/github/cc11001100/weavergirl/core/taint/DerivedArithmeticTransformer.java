package com.github.cc11001100.weavergirl.core.taint;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;

/**
 * Makes an application class's integer arithmetic results visible to the taint engine: at each
 * {@code IADD}/{@code LADD}/… the two operands and the result are handed to
 * {@link com.github.cc11001100.weavergirl.api.taint.TaintPropagation#propagateDerived}, so a
 * number computed from parsed request data (a length, an offset) keeps its origin when it is later
 * rendered back to text.
 *
 * <p>Why a raw transformer: operands and results live on the operand stack and never cross a call
 * site or a field, so no declarative interceptor or call-site sensor can see them. The rewrite adds
 * straight-line code only - no branch targets, so the stack-map frames stay valid - and calls a
 * bootstrap-resolved class, so no application class links a product type.
 *
 * <p>Every site gets its own scratch slots. Sharing slots across sites is the mistake
 * {@code ArithmeticWeaver} documents: the verifier merges the types written to one local at
 * different points and a mixed int/long method then fails with "long_2nd is not assignable to
 * long".
 *
 * <p>Gated by {@code -Dweavergirl.taint.derivedArithmetic=true}: rewriting every arithmetic
 * instruction is real work, so an engine that does not track derived numbers does not pay for it.
 *
 * @since 1.1.0
 */
public final class DerivedArithmeticTransformer implements ClassFileTransformer {

  public static final String ENABLE_PROPERTY = "weavergirl.taint.derivedArithmetic";

  private static final String PROPAGATION =
      "com/github/cc11001100/weavergirl/api/taint/TaintPropagation";
  /** {@code (long, Object[])V}: the result plus its two operands (varargs). */
  private static final String DERIVED = "(J[Ljava/lang/Object;)V";
  /** {@code (double, Object[])V}: the result plus its two operands (varargs). */
  private static final String DERIVED_DECIMAL = "(D[Ljava/lang/Object;)V";

  private static final java.util.Set<Integer> INT_BINARY =
      new java.util.HashSet<Integer>(java.util.Arrays.asList(
          Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.IDIV, Opcodes.IREM, Opcodes.ISHL,
          Opcodes.ISHR, Opcodes.IUSHR, Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR));

  private static final java.util.Set<Integer> FLOAT_BINARY =
      new java.util.HashSet<Integer>(java.util.Arrays.asList(
          Opcodes.FADD, Opcodes.FSUB, Opcodes.FMUL, Opcodes.FDIV, Opcodes.FREM));

  private static final java.util.Set<Integer> DOUBLE_BINARY =
      new java.util.HashSet<Integer>(java.util.Arrays.asList(
          Opcodes.DADD, Opcodes.DSUB, Opcodes.DMUL, Opcodes.DDIV, Opcodes.DREM));

  private static final java.util.Set<Integer> LONG_BINARY =
      new java.util.HashSet<Integer>(java.util.Arrays.asList(
          Opcodes.LADD, Opcodes.LSUB, Opcodes.LMUL, Opcodes.LDIV, Opcodes.LREM, Opcodes.LSHL,
          Opcodes.LSHR, Opcodes.LUSHR, Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR));

  /**
   * The long operators whose second operand is an int, not a long. They need their own template:
   * the two-long parking code would store the shift count as a long and the verifier rejects the
   * method.
   */
  private static final java.util.Set<Integer> LONG_SHIFT =
      new java.util.HashSet<Integer>(java.util.Arrays.asList(
          Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR));

  private final boolean enabled;

  public DerivedArithmeticTransformer(boolean enabled) {
    this.enabled = enabled;
  }

  @Override
  public byte[] transform(
      ClassLoader loader,
      String className,
      Class<?> classBeingRedefined,
      ProtectionDomain domain,
      byte[] classfileBuffer) {
    if (!enabled || classfileBuffer == null || className == null) {
      return null;
    }
    if (className.startsWith("com/github/cc11001100/weavergirl/")
        || className.startsWith("net/bytebuddy/")
        || className.startsWith("java/")
        || className.startsWith("jdk/")
        || className.startsWith("sun/")
        || className.startsWith("org/eclipse/jetty/")
        || className.startsWith("org/h2/")
        || className.startsWith("org/slf4j/")) {
      return null;
    }
    try {
      return weave(classfileBuffer);
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static byte[] weave(byte[] classfileBuffer) {
    ClassReader reader = new ClassReader(classfileBuffer);
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    // Pre-read each method's local count: scratch slots must start past the body's own locals,
    // not just past the arguments. Using argument count put the scratch slots on top of locals a
    // method declares later, which the verifier rejects ("Bad local variable type").
    final java.util.Map<String, Integer> maxLocals = new java.util.HashMap<String, Integer>();
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          @Override
          public MethodVisitor visitMethod(int a, String n, String d, String s2, String[] e) {
            final String key = n + d;
            return new MethodVisitor(Opcodes.ASM9) {
              @Override
              public void visitMaxs(int maxStack, int maxLocalsCount) {
                maxLocals.put(key, maxLocalsCount);
              }
            };
          }
        },
        ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
    Adapter adapter = new Adapter(writer, maxLocals);
    reader.accept(adapter, 0);
    return adapter.changed ? writer.toByteArray() : null;
  }

  private static final class Adapter extends ClassVisitor {
    private final java.util.Map<String, Integer> maxLocals;
    boolean changed;

    Adapter(ClassVisitor next, java.util.Map<String, Integer> maxLocals) {
      super(Opcodes.ASM9, next);
      this.maxLocals = maxLocals;
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor next = super.visitMethod(access, name, descriptor, signature, exceptions);
      if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
          || "<clinit>".equals(name)) {
        return next;
      }
      // First scratch slot is past the method's own body locals (arguments plus every local it
      // declares); each site takes six more, so no two sites ever write the same local (see the
      // class comment on the verifier merge).
      int first = maxLocals.containsKey(name + descriptor)
          ? maxLocals.get(name + descriptor)
          : 8;
      for (Type argument : Type.getArgumentTypes(descriptor)) {
        first = Math.max(first, ((access & Opcodes.ACC_STATIC) == 0 ? 1 : 0));
      }
      final int[] nextSlot = {Math.max(first, 1)};
      return new MethodVisitor(Opcodes.ASM9, next) {
        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
          super.visitMaxs(maxStack + 8, Math.max(maxLocals, nextSlot[0]));
        }

        @Override
        public void visitInsn(int opcode) {
          boolean intOp = INT_BINARY.contains(opcode);
          boolean longOp = LONG_BINARY.contains(opcode);
          boolean floatOp = FLOAT_BINARY.contains(opcode) || DOUBLE_BINARY.contains(opcode);
          if (!intOp && !longOp && !floatOp) {
            super.visitInsn(opcode);
            return;
          }
          int slot = nextSlot[0];
          boolean isFloatSite = FLOAT_BINARY.contains(opcode);
          boolean isDoubleSite = DOUBLE_BINARY.contains(opcode);
          nextSlot[0] += isFloatSite ? 3 : 6;
          if (isFloatSite || isDoubleSite) {
            boolean isFloat = isFloatSite;
            int store = isFloat ? Opcodes.FSTORE : Opcodes.DSTORE;
            int load = isFloat ? Opcodes.FLOAD : Opcodes.DLOAD;
            int size = isFloat ? 1 : 2;
            super.visitVarInsn(store, slot);
            super.visitVarInsn(store, slot + size);
            super.visitVarInsn(load, slot + size);
            super.visitVarInsn(load, slot);
            super.visitInsn(opcode);
            super.visitVarInsn(store, slot + size * 2);
            super.visitVarInsn(load, slot + size * 2);
            super.visitInsn(size == 1 ? Opcodes.F2D : Opcodes.NOP);
            super.visitInsn(Opcodes.ICONST_2);
            super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
            super.visitInsn(Opcodes.DUP);
            super.visitInsn(Opcodes.ICONST_0);
            boxFloating(slot + size, isFloat);
            super.visitInsn(Opcodes.AASTORE);
            super.visitInsn(Opcodes.DUP);
            super.visitInsn(Opcodes.ICONST_1);
            boxFloating(slot, isFloat);
            super.visitInsn(Opcodes.AASTORE);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC, PROPAGATION, "propagateDerivedDecimal", DERIVED_DECIMAL, false);
            super.visitVarInsn(load, slot + size * 2);
            changed = true;
            return;
          }
          if (LONG_SHIFT.contains(opcode)) {
            // A long shift is the one long-shaped operator whose second operand is an int: the
            // stack holds [long, int], not [long, long]. Parking the int with LSTORE (what the
            // two-long template below does) claims a second slot for it and the verifier rejects
            // the method with "long_2nd is not assignable to long" — so the shift count is parked
            // as an int and boxed as an Integer.
            super.visitVarInsn(Opcodes.ISTORE, slot);
            super.visitVarInsn(Opcodes.LSTORE, slot + 1);
            super.visitVarInsn(Opcodes.LLOAD, slot + 1);
            super.visitVarInsn(Opcodes.ILOAD, slot);
            super.visitInsn(opcode);
            super.visitVarInsn(Opcodes.LSTORE, slot + 3);
            super.visitVarInsn(Opcodes.LLOAD, slot + 3);
            super.visitInsn(Opcodes.ICONST_2);
            super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
            super.visitInsn(Opcodes.DUP);
            super.visitInsn(Opcodes.ICONST_0);
            boxLong(slot + 1);
            super.visitInsn(Opcodes.AASTORE);
            super.visitInsn(Opcodes.DUP);
            super.visitInsn(Opcodes.ICONST_1);
            boxInt(slot);
            super.visitInsn(Opcodes.AASTORE);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC, PROPAGATION, "propagateDerived", DERIVED, false);
            super.visitVarInsn(Opcodes.LLOAD, slot + 3);
            changed = true;
            return;
          }
          if (longOp) {
            // [v1, v2] -> park both -> reload, op, park result -> build [result, box(v1), box(v2)]
            // -> hook -> [result].
            super.visitVarInsn(Opcodes.LSTORE, slot);
            super.visitVarInsn(Opcodes.LSTORE, slot + 2);
            super.visitVarInsn(Opcodes.LLOAD, slot + 2);
            super.visitVarInsn(Opcodes.LLOAD, slot);
            super.visitInsn(opcode);
            super.visitVarInsn(Opcodes.LSTORE, slot + 4);
            super.visitVarInsn(Opcodes.LLOAD, slot + 4);
            super.visitInsn(Opcodes.ICONST_2);
            super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
            super.visitInsn(Opcodes.DUP);
            super.visitInsn(Opcodes.ICONST_0);
            boxLong(slot + 2);
            super.visitInsn(Opcodes.AASTORE);
            super.visitInsn(Opcodes.DUP);
            super.visitInsn(Opcodes.ICONST_1);
            boxLong(slot);
            super.visitInsn(Opcodes.AASTORE);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC, PROPAGATION, "propagateDerived", DERIVED, false);
            super.visitVarInsn(Opcodes.LLOAD, slot + 4);
            changed = true;
            return;
          }
          // int path: slot(v2), slot+1(v1), slot+2(result).
          super.visitVarInsn(Opcodes.ISTORE, slot);
          super.visitVarInsn(Opcodes.ISTORE, slot + 1);
          super.visitVarInsn(Opcodes.ILOAD, slot + 1);
          super.visitVarInsn(Opcodes.ILOAD, slot);
          super.visitInsn(opcode);
          super.visitVarInsn(Opcodes.ISTORE, slot + 2);
          super.visitVarInsn(Opcodes.ILOAD, slot + 2);
          super.visitInsn(Opcodes.I2L);
          super.visitInsn(Opcodes.ICONST_2);
          super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
          super.visitInsn(Opcodes.DUP);
          super.visitInsn(Opcodes.ICONST_0);
          boxInt(slot + 1);
          super.visitInsn(Opcodes.AASTORE);
          super.visitInsn(Opcodes.DUP);
          super.visitInsn(Opcodes.ICONST_1);
          boxInt(slot);
          super.visitInsn(Opcodes.AASTORE);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC, PROPAGATION, "propagateDerived", DERIVED, false);
          super.visitVarInsn(Opcodes.ILOAD, slot + 2);
          changed = true;
        }

        private void boxInt(int at) {
          super.visitVarInsn(Opcodes.ILOAD, at);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;",
              false);
        }

        private void boxFloating(int at, boolean isFloat) {
          if (isFloat) {
            super.visitVarInsn(Opcodes.FLOAD, at);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false);
          } else {
            super.visitVarInsn(Opcodes.DLOAD, at);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
          }
        }

        private void boxLong(int at) {
          super.visitVarInsn(Opcodes.LLOAD, at);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false);
        }
      };
    }
  }
}
