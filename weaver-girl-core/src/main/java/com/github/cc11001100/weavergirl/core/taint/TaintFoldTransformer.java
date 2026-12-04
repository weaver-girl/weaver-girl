package com.github.cc11001100.weavergirl.core.taint;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;

/**
 * Hooks the JDK "fold" methods that the ByteBuddy AgentBuilder path cannot re-define reliably on
 * Java 21 — {@code java.util.Base64$Decoder}/{@code $Encoder} and {@code java.util.Arrays}. It is a
 * raw {@link ClassFileTransformer}: {@code addTransformer + retransformClasses}, then an ASM rewrite
 * that appends one {@code TaintPropagation} call before each {@code ARETURN}.
 *
 * <p>The rewrite only adds straight-line instructions (no new branch targets), so it keeps the
 * reader's stack map frames and lets ASM recompute the max stack. The inserted call's descriptor is
 * the plain method descriptor {@code (args)ret} — the earlier attempt embedded the method name in
 * the descriptor, which ASM read as a field signature and crashed the JVM.
 */
public final class TaintFoldTransformer implements ClassFileTransformer {

  public static final TaintFoldTransformer INSTANCE = new TaintFoldTransformer();

  private static final String PROPAGATION =
      "com/github/cc11001100/weavergirl/api/taint/TaintPropagation";
  /** {@code (Object source, Object target)V} — the plain descriptor, no method name in it. */
  private static final String PROPAGATE = "(Ljava/lang/Object;Ljava/lang/Object;)V";
  /** {@code (Object dest, Object source, int from, int to)V}. */
  private static final String PROPAGATE_ARRAY = "(Ljava/lang/Object;Ljava/lang/Object;II)V";
  /** {@code (CharSequence result, CharSequence source)V}. */
  private static final String SLICE_COPY =
      "(Ljava/lang/CharSequence;Ljava/lang/CharSequence;)V";

  private TaintFoldTransformer() {
  }

  @Override
  public byte[] transform(
      ClassLoader loader,
      String className,
      Class<?> classBeingRedefined,
      ProtectionDomain protectionDomain,
      byte[] classfileBuffer) {
    if (classfileBuffer == null || className == null) {
      return null;
    }
    try {
      if ("java/util/Base64$Decoder".equals(className)) {
        return rewrite(classfileBuffer, new Base64Hook(false));
      }
      if ("java/util/Base64$Encoder".equals(className)) {
        return rewrite(classfileBuffer, new Base64Hook(true));
      }
      if ("java/util/Arrays".equals(className)) {
        return rewriteArrays(classfileBuffer);
      }
      return null;
    } catch (Throwable ignored) {
      return null; // a failed rewrite leaves the class untouched
    }
  }

  private static byte[] rewrite(byte[] classfileBuffer, Hook hook) {
    ClassReader reader = new ClassReader(classfileBuffer);
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    FoldVisitor visitor = new FoldVisitor(writer, hook);
    reader.accept(visitor, 0);
    return visitor.changed ? writer.toByteArray() : null;
  }

  /** Which methods to rewrite and how (the descriptor decides the insert shape). */
  private interface Hook {
    /** Whether this method is a fold point; true = rewrite. */
    boolean matches(String name, String descriptor);
  }

  private static final class Base64Hook implements Hook {
    private final boolean encoder;

    Base64Hook(boolean encoder) {
      this.encoder = encoder;
    }

    @Override
    public boolean matches(String name, String descriptor) {
      if (encoder) {
        // encodeToString(byte[])String and encode(byte[])byte[]
        return ("encodeToString".equals(name) && "([B)Ljava/lang/String;".equals(descriptor))
            || ("encode".equals(name) && "([B)[B".equals(descriptor));
      }
      // decode(String)byte[]
      return "decode".equals(name) && "(Ljava/lang/String;)[B".equals(descriptor);
    }
  }

  private static byte[] rewriteArrays(byte[] classfileBuffer) {
    ClassReader reader = new ClassReader(classfileBuffer);
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    ArraysVisitor visitor = new ArraysVisitor(writer);
    reader.accept(visitor, 0);
    return visitor.changed ? writer.toByteArray() : null;
  }

  /** {@code Arrays.copyOf(char[],int)} / {@code copyOfRange(char[],from,to)} are static. */
  private static final class ArraysVisitor extends ClassVisitor {
    boolean changed;

    ArraysVisitor(ClassVisitor delegate) {
      super(Opcodes.ASM9, delegate);
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String desc, String sig, String[] exc) {
      MethodVisitor d = super.visitMethod(access, name, desc, sig, exc);
      if ("copyOf".equals(name) && "([CI)[C".equals(desc)) {
        changed = true;
        return new ArrayCopyMethodVisitor(d, /*range*/ false);
      }
      if ("copyOfRange".equals(name) && "([CII)[C".equals(desc)) {
        changed = true;
        return new ArrayCopyMethodVisitor(d, /*range*/ true);
      }
      return d;
    }
  }

  /**
   * {@code ARETURN} stack is [result]. Static method: slot 0 = source char[], then from/to.
   * Emits {@code propagateArrayCopy(result, source, from, to)} and returns the result.
   */
  private static final class ArrayCopyMethodVisitor extends MethodVisitor {
    private static final int TMP = 8;
    private final boolean range;

    ArrayCopyMethodVisitor(MethodVisitor delegate, boolean range) {
      super(Opcodes.ASM9, delegate);
      this.range = range;
    }

    @Override
    public void visitInsn(int opcode) {
      if (opcode == Opcodes.ARETURN) {
        super.visitVarInsn(Opcodes.ASTORE, TMP); // tmp = result
        super.visitVarInsn(Opcodes.ALOAD, TMP);  // dest
        super.visitVarInsn(Opcodes.ALOAD, 0);    // source
        if (range) {
          super.visitVarInsn(Opcodes.ILOAD, 1);  // from
          super.visitVarInsn(Opcodes.ILOAD, 2);  // to
        } else {
          super.visitInsn(Opcodes.ICONST_0);     // from = 0
          super.visitVarInsn(Opcodes.ALOAD, 0);
          super.visitInsn(Opcodes.ARRAYLENGTH);  // to = source.length
        }
        super.visitMethodInsn(
            Opcodes.INVOKESTATIC, PROPAGATION, "propagateArrayCopy", PROPAGATE_ARRAY, false);
        super.visitVarInsn(Opcodes.ALOAD, TMP);  // result
      }
      super.visitInsn(opcode);
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
      super.visitMaxs(maxStack + 4, Math.max(maxLocals, TMP + 1));
    }
  }

  private static final class FoldVisitor extends ClassVisitor {
    private final Hook hook;
    boolean changed;

    FoldVisitor(ClassVisitor delegate, Hook hook) {
      super(Opcodes.ASM9, delegate);
      this.hook = hook;
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
      if (hook.matches(name, descriptor)) {
        changed = true;
        return new FoldMethodVisitor(delegate, /*arrayCopy*/ false);
      }
      return delegate;
    }
  }

  /**
   * At each {@code ARETURN} (stack: [result]) emits
   * {@code TaintPropagation.propagate(arg, result)} (instance method: slot 1 is the argument), then
   * reloads the result to return. A free local slot (fixed at 8, above the locals these JDK methods
   * use) holds the result across the call; the max locals is raised to cover it.
   */
  private static final class FoldMethodVisitor extends MethodVisitor {
    private static final int TMP = 8;
    private final boolean arrayCopy;

    FoldMethodVisitor(MethodVisitor delegate, boolean arrayCopy) {
      super(Opcodes.ASM9, delegate);
      this.arrayCopy = arrayCopy;
    }

    @Override
    public void visitInsn(int opcode) {
      if (opcode == Opcodes.ARETURN) {
        super.visitVarInsn(Opcodes.ASTORE, TMP); // tmp = result
        super.visitVarInsn(Opcodes.ALOAD, 1);    // arg (instance method slot 1)
        super.visitVarInsn(Opcodes.ALOAD, TMP);  // [arg, result]
        super.visitMethodInsn(Opcodes.INVOKESTATIC, PROPAGATION, "propagate", PROPAGATE, false);
        super.visitVarInsn(Opcodes.ALOAD, TMP);  // [result]
      }
      super.visitInsn(opcode);
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
      super.visitMaxs(maxStack + 3, Math.max(maxLocals, TMP + 1));
    }
  }

  /** {@code StringBuilder(String)} / {@code (CharSequence)} ctor: exact slice copy from the arg. */
  private static byte[] rewriteBuilder(byte[] classfileBuffer) {
    ClassReader reader = new ClassReader(classfileBuffer);
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    BuilderVisitor visitor = new BuilderVisitor(writer);
    reader.accept(visitor, 0);
    return visitor.changed ? writer.toByteArray() : null;
  }

  private static final class BuilderVisitor extends ClassVisitor {
    boolean changed;

    BuilderVisitor(ClassVisitor d) {
      super(Opcodes.ASM9, d);
    }

    @Override
    public MethodVisitor visitMethod(
        int acc, String name, String desc, String sig, String[] exc) {
      MethodVisitor d = super.visitMethod(acc, name, desc, sig, exc);
      if ("<init>".equals(name)
          && ("(Ljava/lang/String;)V".equals(desc) || "(Ljava/lang/CharSequence;)V".equals(desc))) {
        changed = true;
        return new MethodVisitor(Opcodes.ASM9, d) {
          @Override
          public void visitInsn(int op) {
            if (op == Opcodes.RETURN) {
              super.visitVarInsn(Opcodes.ALOAD, 0); // this
              super.visitVarInsn(Opcodes.ALOAD, 1); // the argument
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC, PROPAGATION, "propagateSliceCopy", SLICE_COPY, false);
            }
            super.visitInsn(op);
          }

          @Override
          public void visitMaxs(int ms, int ml) {
            super.visitMaxs(ms + 2, ml);
          }
        };
      }
      return d;
    }
  }


}
