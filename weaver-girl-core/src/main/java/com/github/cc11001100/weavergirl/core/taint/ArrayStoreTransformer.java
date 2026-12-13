package com.github.cc11001100.weavergirl.core.taint;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;

/**
 * Makes primitive array element writes visible to the taint engine: at each {@code castore} /
 * {@code bastore} the (array, index, element) triple is handed to
 * {@link com.github.cc11001100.weavergirl.api.taint.TaintPropagation#propagateElementWrite}, so a
 * {@code chars[i] = raw.charAt(0)} marks the one-character window the slot holds and a later
 * {@code new String(chars)} keeps the flow.
 *
 * <p>Primitive element writes are invisible to every declarative hook: {@code castore} is a single
 * instruction, not a call. The rewrite parks the triple in per-site scratch locals, calls the
 * bootstrap-resolved helper, then lets the store run. Straight-line only, so the frames and the
 * class shape are untouched.
 *
 * <p>Gated by {@code -Dweavergirl.taint.arrayStore=true}.
 *
 * @since 1.1.0
 */
public final class ArrayStoreTransformer implements ClassFileTransformer {

  public static final String ENABLE_PROPERTY = "weavergirl.taint.arrayStore";

  private static final String PROPAGATION =
      "com/github/cc11001100/weavergirl/api/taint/TaintPropagation";
  /** {@code (Object array, int index, Object element)V}. */
  private static final String HOOK = "(Ljava/lang/Object;ILjava/lang/Object;)V";

  /**
   * The property naming the package prefixes to weave, comma separated. Empty (the default) means
   * every non-JDK class, which is a large surface: a store woven into a library's hot loop can
   * change how the JIT compiles it. Real deployments name their application packages.
   */
  public static final String PACKAGES_PROPERTY = "weavergirl.taint.arrayStorePackages";

  private final boolean enabled;
  private final String[] packagePrefixes;

  public ArrayStoreTransformer(boolean enabled) {
    this.enabled = enabled;
    String configured = System.getProperty(PACKAGES_PROPERTY, "");
    String[] parts = configured.split(",");
    java.util.List<String> kept = new java.util.ArrayList<String>();
    for (String part : parts) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        kept.add(trimmed.replace('.', '/'));
      }
    }
    this.packagePrefixes = kept.toArray(new String[0]);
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
        || className.startsWith("sun/")) {
      return null;
    }
    if (packagePrefixes.length > 0) {
      boolean selected = false;
      for (String prefix : packagePrefixes) {
        if (className.startsWith(prefix)) {
          selected = true;
          break;
        }
      }
      if (!selected) {
        return null;
      }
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
    // Scratch locals start past the method's own body locals, read from the first pass.
    final java.util.Map<String, Integer> maxLocals = new java.util.HashMap<String, Integer>();
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          @Override
          public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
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
      final int[] nextSlot = {
        maxLocals.containsKey(name + descriptor) ? Math.max(maxLocals.get(name + descriptor), 1) : 8
      };
      return new MethodVisitor(Opcodes.ASM9, next) {
        @Override
        public void visitMaxs(int maxStack, int maxLocalsCount) {
          super.visitMaxs(maxStack + 6, Math.max(maxLocalsCount, nextSlot[0]));
        }

        @Override
        public void visitInsn(int opcode) {
          if (opcode != Opcodes.CASTORE && opcode != Opcodes.BASTORE) {
            super.visitInsn(opcode);
            return;
          }
          int slot = nextSlot[0];
          nextSlot[0] += 3;
          // [array, index, value] -> park all three -> reload + hook -> reload + store.
          super.visitVarInsn(Opcodes.ISTORE, slot + 2);   // value (char/byte widen to int)
          super.visitVarInsn(Opcodes.ISTORE, slot + 1);   // index
          super.visitVarInsn(Opcodes.ASTORE, slot);       // array
          super.visitVarInsn(Opcodes.ALOAD, slot);
          super.visitVarInsn(Opcodes.ILOAD, slot + 1);
          super.visitVarInsn(Opcodes.ILOAD, slot + 2);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;",
              false);
          super.visitMethodInsn(Opcodes.INVOKESTATIC, PROPAGATION, "propagateElementWrite",
              HOOK, false);
          super.visitVarInsn(Opcodes.ALOAD, slot);
          super.visitVarInsn(Opcodes.ILOAD, slot + 1);
          super.visitVarInsn(Opcodes.ILOAD, slot + 2);
          super.visitInsn(opcode);
          changed = true;
        }
      };
    }
  }
}
