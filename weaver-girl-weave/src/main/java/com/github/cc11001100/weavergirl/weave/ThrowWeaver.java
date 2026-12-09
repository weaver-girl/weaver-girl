package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Reports every exception a selected method throws, at the instruction that throws it.
 *
 * <p>This is jvm-sandbox's {@code THROWS} event (and the Greys {@code throw} watch). It is not
 * the same as the entry/exit advice's exceptional path: that fires only when the exception
 * <em>leaves</em> the method, so an exception thrown and caught inside the same method is invisible
 * to it. This weaver hooks every {@code ATHROW}, so the hook sees each throw as it happens, with the
 * exception object and the source line it came from.
 *
 * <p>The exception is handed to the hook and then re-thrown unchanged. A hook cannot replace or
 * swallow it here — that is the catch protocol's job, which runs at a try-block handler or method
 * exit — because the throw site is exactly where the JVM has decided to unwind; anything else would
 * change the method's semantics.
 *
 * <p>The line number comes from the class file's {@code LineNumberTable}; a class compiled without
 * debug information reports line {@code -1} rather than a fabricated one.
 *
 * @since 1.0.0
 */
public final class ThrowWeaver {

  /**
   * One method whose throws are reported.
   *
   * @param methodName the method name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param throwHook the hook called at each {@code ATHROW}, taking (Throwable, int line)
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String throwHook;

    /**
     * Creates a plan.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param throwHook the hook name, with descriptor {@code (Ljava/lang/Throwable;I)V}
     */
    public Plan(String methodName, String methodDescriptor, String hookOwner, String throwHook) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.throwHook = throwHook;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private ThrowWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the methods whose throws are reported
   * @return the rewritten bytes; unchanged when nothing matched
   */
  public static byte[] weave(byte[] classFile, List<Plan> plans) {
    if (plans == null || plans.isEmpty()) {
      return classFile;
    }
    ClassReader reader = new ClassReader(classFile);
    ClassWriter writer =
        new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES) {
          @Override
          protected String getCommonSuperClass(String typeA, String typeB) {
            // Read the hierarchy from class files, never load: a related pair (a Throwable and its
            // subclass) merged to Object is rejected by the verifier where the code relies on the
            // narrower type, and a class being defined cannot be looked up at all.
            return ClassFileMetadata.commonSuperType(
                typeA, typeB, Thread.currentThread().getContextClassLoader());
          }
        };
    // Pre-read each method's local count: the scratch slot for the threw exception must sit past
    // every slot the body already uses, or a live body local would be clobbered on the path an
    // enclosing try/catch handler observes.
    final java.util.Map<String, Integer> maxLocalsByMethod = new java.util.HashMap<>();
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          @Override
          public MethodVisitor visitMethod(
              int a, String n, String d, String s2, String[] e) {
            final String key = n + d;
            return new MethodVisitor(Opcodes.ASM9) {
              @Override
              public void visitMaxs(int maxStack, int maxLocals) {
                maxLocalsByMethod.put(key, maxLocals);
              }
            };
          }
        },
        ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
    Adapter adapter = new Adapter(writer, plans, maxLocalsByMethod);
    // EXPAND_FRAMES so the writer rebuilds a consistent StackMapTable after the inserted code;
    // the throw hook is a plain statement and does not change locals, so the frames are stable.
    reader.accept(adapter, ClassReader.EXPAND_FRAMES);
    return adapter.wovenAnything ? writer.toByteArray() : classFile;
  }

  /** Emits the hook call before each ATHROW of a selected method. */
  private static final class Adapter extends ClassVisitor {
    private final List<Plan> plans;
    private final java.util.Map<String, Integer> maxLocalsByMethod;
    boolean wovenAnything;

    Adapter(
        ClassVisitor next, List<Plan> plans, java.util.Map<String, Integer> maxLocalsByMethod) {
      super(Opcodes.ASM9, next);
      this.plans = plans;
      this.maxLocalsByMethod = maxLocalsByMethod;
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor next = super.visitMethod(access, name, descriptor, signature, exceptions);
      if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
        return next;
      }
      // A class initializer can throw during class init, but observing it here adds no value and
      // the throw weaving there has no frame budget to spare; a constructor's exceptional path is
      // already covered by the method protocol.
      if ("<clinit>".equals(name)) {
        return next;
      }
      Plan selected = null;
      for (int i = 0; i < plans.size(); i++) {
        if (plans.get(i).selects(name, descriptor)) {
          selected = plans.get(i);
          break;
        }
      }
      if (selected == null) {
        return next;
      }
      wovenAnything = true;
      final Plan plan = selected;
      final String key = name + descriptor;
      final int scratchSlot = maxLocalsByMethod.containsKey(key) ? maxLocalsByMethod.get(key) : -1;
      return new MethodVisitor(Opcodes.ASM9, next) {
        /** The source line of the instruction emitted since the last line-table entry. */
        private int currentLine = -1;

        @Override
        public void visitLineNumber(int line, Label start) {
          currentLine = line;
          super.visitLineNumber(line, start);
        }

        @Override
        public void visitInsn(int opcode) {
          if (opcode == Opcodes.ATHROW && scratchSlot >= 0) {
            // The exception is on the stack. Park it, hand (throwable, line) to the hook, reload
            // and re-throw — a hook that consumed the value would leave ATHROW with nothing to pop.
            super.visitVarInsn(Opcodes.ASTORE, scratchSlot);
            super.visitVarInsn(Opcodes.ALOAD, scratchSlot);
            pushInt(currentLine);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                plan.hookOwner,
                plan.throwHook,
                "(Ljava/lang/Throwable;I)V",
                false);
            super.visitVarInsn(Opcodes.ALOAD, scratchSlot);
            // Fall through to emit the ATHROW itself.
          }
          super.visitInsn(opcode);
        }

        private void pushInt(int value) {
          if (value >= -1 && value <= 5) {
            super.visitInsn(Opcodes.ICONST_0 + value);
          } else if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
            super.visitIntInsn(Opcodes.BIPUSH, value);
          } else if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) {
            super.visitIntInsn(Opcodes.SIPUSH, value);
          } else {
            super.visitLdcInsn(value);
          }
        }
      };
    }
  }
}
