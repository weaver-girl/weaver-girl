package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Hands the arguments of a selected call site to the taint sink, at the caller.
 *
 * <p>The callee may be in {@code java.*} ({@code Runtime.exec}, {@code Statement.execute}) or in a
 * library the product does not edit — neither can be woven. The arguments are still on the caller's
 * operand stack before the {@code invoke}, so a pure-ASM pass parks them, rebuilds them as an
 * {@code Object[]}, calls {@code Taint.sink(kind, args...)} and restores them. The callee's class is
 * never touched.
 *
 * <p>This is the sink counterpart of {@code CallArgsWeaver}: that one reports the arguments to a
 * hook, this one makes them findings through the base's sink pipeline. The values are boxed by their
 * declared type; a constructor invocation is skipped (its receiver is an uninitialized object, which
 * the verifier forbids handing to a call).
 *
 * <p>The emitted call is guarded by an {@code emitting} flag so the sink call itself is never
 * treated as a call site to check (a wildcard plan would otherwise recurse).
 *
 * @since 1.0.0
 */
public final class CallSiteSinkWeaver {

  /** The sink runtime every woven call targets. */
  static final String TAINT_OWNER = "com/github/cc11001100/weavergirl/api/taint/Taint";

  /** {@code public static boolean sink(String, Object...)}. */
  static final String SINK_DESCRIPTOR = "(Ljava/lang/String;[Ljava/lang/Object;)Z";

  /**
   * One callee whose call sites are checked.
   *
   * @param calleeOwner the callee's internal name ({@code java/lang/Runtime}), or null for any
   * @param calleeName the callee's method name, or null for any; a null name never matches a
   *     constructor
   * @param calleeDescriptor the callee's JVM descriptor, or null for any
   * @param sinkKind the sink label recorded in the finding
   * @param argumentIndexes the formal-parameter positions to check, or null for all
   */
  public static final class Plan {
    private final String calleeOwner;
    private final String calleeName;
    private final String calleeDescriptor;
    private final String sinkKind;
    private final int[] argumentIndexes;
    private final boolean returnValue;
    private final boolean blockOnHit;

    /**
     * Creates a plan.
     *
     * @param calleeOwner the callee owner's internal name, or null for any
     * @param calleeName the callee name, or null for any
     * @param calleeDescriptor the callee descriptor, or null for any
     * @param sinkKind the sink label
     * @param argumentIndexes the positions to check, or null for all
     */
    public Plan(
        String calleeOwner,
        String calleeName,
        String calleeDescriptor,
        String sinkKind,
        int[] argumentIndexes) {
      this(calleeOwner, calleeName, calleeDescriptor, sinkKind, argumentIndexes, false, false);
    }

    /**
     * Creates a plan, optionally checking the call's return value.
     *
     * @param calleeOwner the callee owner's internal name, or null for any
     * @param calleeName the callee name, or null for any
     * @param calleeDescriptor the callee descriptor, or null for any
     * @param sinkKind the sink label
     * @param argumentIndexes the positions to check, or null for all
     * @param returnValue true to check the value the call returned
     */
    public Plan(
        String calleeOwner,
        String calleeName,
        String calleeDescriptor,
        String sinkKind,
        int[] argumentIndexes,
        boolean returnValue) {
      this(
          calleeOwner, calleeName, calleeDescriptor, sinkKind, argumentIndexes, returnValue, false);
    }

    /**
     * Creates a plan, optionally refusing the call when a checked argument is tainted.
     *
     * <p>Refusing a call site means the callee does not run at all: the check happens before the
     * {@code invoke}, and on a hit the site answers the callee's return type's zero value
     * ({@code void} just continues). This is the only way a call-site rule can block — once the
     * callee ran, its side effects are already out.
     *
     * @param calleeOwner the callee owner's internal name, or null for any
     * @param calleeName the callee name, or null for any
     * @param calleeDescriptor the callee descriptor, or null for any
     * @param sinkKind the sink label
     * @param argumentIndexes the positions to check, or null for all
     * @param returnValue true to check the value the call returned
     * @param blockOnHit true to refuse the call when a checked argument is tainted
     * @since 1.0.0
     */
    public Plan(
        String calleeOwner,
        String calleeName,
        String calleeDescriptor,
        String sinkKind,
        int[] argumentIndexes,
        boolean returnValue,
        boolean blockOnHit) {
      this.calleeOwner = calleeOwner;
      this.calleeName = calleeName;
      this.calleeDescriptor = calleeDescriptor;
      this.sinkKind = sinkKind;
      this.argumentIndexes = argumentIndexes == null ? null : argumentIndexes.clone();
      this.returnValue = returnValue;
      this.blockOnHit = blockOnHit;
    }

    boolean selects(String owner, String name, String descriptor) {
      if (calleeOwner != null && !calleeOwner.equals(owner)) {
        return false;
      }
      if (calleeName != null && !calleeName.equals(name)) {
        return false;
      }
      return calleeDescriptor == null || calleeDescriptor.equals(descriptor);
    }
  }

  /**
   * One method whose call sites are checked.
   *
   * @param methodName the woven method's name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   */
  public static final class Target {
    private final String methodName;
    private final String methodDescriptor;

    /**
     * Creates a target.
     *
     * @param methodName the method name, or null
     * @param methodDescriptor the descriptor, or null
     */
    public Target(String methodName, String methodDescriptor) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private CallSiteSinkWeaver() {}

  /**
   * Instruments the target methods to check the planned call sites' arguments.
   *
   * @param classFile the original bytes
   * @param targets the methods whose call sites are checked
   * @param plans the callees to check
   * @return the rewritten bytes; unchanged when nothing matched
   */
  public static byte[] weave(byte[] classFile, List<Target> targets, List<Plan> plans) {
    if (targets == null || targets.isEmpty() || plans == null || plans.isEmpty()) {
      return classFile;
    }
    ClassReader reader = new ClassReader(classFile);
    ClassWriter writer =
        new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES) {
          @Override
          protected String getCommonSuperClass(String typeA, String typeB) {
            // Never return Object for two related types: a frame that merges a Throwable and its
            // subclass into Object is rejected when the next instruction invokes a method that
            // declares the narrower type (the reported VerifyError in DbException.<clinit>).
            // SafeHierarchy reads class-file headers instead of loading anything, so it is safe
            // while the JVM is defining the class.
            return ClassFileMetadata.commonSuperType(
                typeA, typeB, Thread.currentThread().getContextClassLoader());
          }
        };
    // Pre-read each method's local count so parked arguments start past every body local.
    final java.util.Map<String, Integer> maxLocals = new java.util.HashMap<>();
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          @Override
          public MethodVisitor visitMethod(
              int a, String n, String d, String s2, String[] e) {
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
    Adapter adapter = new Adapter(writer, targets, plans, maxLocals);
    reader.accept(adapter, ClassReader.EXPAND_FRAMES);
    return adapter.wovenAnything ? writer.toByteArray() : classFile;
  }

  /** Wraps each selected call site with a sink check. */
  private static final class Adapter extends ClassVisitor {
    private final List<Target> targets;
    private final List<Plan> plans;
    private final java.util.Map<String, Integer> maxLocals;
    boolean wovenAnything;

    Adapter(
        ClassVisitor next,
        List<Target> targets,
        List<Plan> plans,
        java.util.Map<String, Integer> maxLocals) {
      super(Opcodes.ASM9, next);
      this.targets = targets;
      this.plans = plans;
      this.maxLocals = maxLocals;
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor next = super.visitMethod(access, name, descriptor, signature, exceptions);
      if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
        return next;
      }
      boolean targetSelected = false;
      for (int i = 0; i < targets.size(); i++) {
        if (targets.get(i).selects(name, descriptor)) {
          targetSelected = true;
          break;
        }
      }
      if (!targetSelected) {
        return next;
      }
      wovenAnything = true;
      final String methodKey = name + descriptor;
      final int fallbackBase = parameterSlots(access, descriptor);
      return new MethodVisitor(Opcodes.ASM9, next) {
        /** True while emitting the sink call, so the call is not itself checked. */
        private boolean emitting;

        @Override
        public void visitMethodInsn(
            int opcode, String owner, String callee, String calleeDesc, boolean isInterface) {
          if (emitting || (opcode == Opcodes.INVOKESPECIAL && "<init>".equals(callee))) {
            super.visitMethodInsn(opcode, owner, callee, calleeDesc, isInterface);
            return;
          }
          Plan plan = null;
          for (int i = 0; i < plans.size(); i++) {
            if (plans.get(i).selects(owner, callee, calleeDesc)) {
              plan = plans.get(i);
              break;
            }
          }
          if (plan == null) {
            super.visitMethodInsn(opcode, owner, callee, calleeDesc, isInterface);
            return;
          }
          emitting = true;
          try {
            emitSink(plan, opcode, owner, callee, calleeDesc, isInterface);
          } finally {
            emitting = false;
          }
        }

        /** Parks the arguments, checks them, restores them, then invokes. */
        private void emitSink(
            Plan plan,
            int opcode,
            String owner,
            String callee,
            String calleeDesc,
            boolean isInterface) {
          Type[] arguments = Type.getArgumentTypes(calleeDesc);
          boolean instance = opcode != Opcodes.INVOKESTATIC;
          int base = maxLocals.containsKey(methodKey) ? maxLocals.get(methodKey) : fallbackBase;
          int receiverSlot = -1;
          int cursor = base;
          if (instance) {
            receiverSlot = cursor++;
          }
          int[] slots = new int[arguments.length];
          for (int i = 0; i < arguments.length; i++) {
            slots[i] = cursor;
            cursor += arguments[i].getSize();
          }
          // Park the arguments in reverse (the top of the stack is the last argument).
          for (int i = arguments.length - 1; i >= 0; i--) {
            super.visitVarInsn(storeOpcode(arguments[i]), slots[i]);
          }
          if (instance) {
            super.visitVarInsn(Opcodes.ASTORE, receiverSlot);
          }
          // Rebuild the checked positions as an Object[] and call Taint.sink(kind, values...).
          int[] check = plan.argumentIndexes;
          int count = 0;
          if (check == null) {
            count = arguments.length;
          } else {
            for (int index : check) {
              if (index >= 0 && index < arguments.length) {
                count++;
              }
            }
          }
          super.visitLdcInsn(plan.sinkKind);
          pushInt(count);
          super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
          int target = 0;
          for (int i = 0; i < arguments.length; i++) {
            if (check != null && !contains(check, i)) {
              continue;
            }
            super.visitInsn(Opcodes.DUP);
            pushInt(target++);
            super.visitVarInsn(loadOpcode(arguments[i]), slots[i]);
            box(arguments[i]);
            super.visitInsn(Opcodes.AASTORE);
          }
          super.visitMethodInsn(Opcodes.INVOKESTATIC, TAINT_OWNER, "sink", SINK_DESCRIPTOR, false);
          if (plan.blockOnHit) {
            // [hit] -> if hit, skip the invoke and answer the return type's zero value.
            Label invokeLabel = new Label();
            Label afterBlock = new Label();
            super.visitJumpInsn(Opcodes.IFEQ, invokeLabel);
            emitZero(calleeDesc);
            super.visitJumpInsn(Opcodes.GOTO, afterBlock);
            super.visitLabel(invokeLabel);
            restoreAndInvoke(
                opcode, owner, callee, calleeDesc, isInterface, instance, receiverSlot,
                arguments, slots);
            super.visitLabel(afterBlock);
          } else {
            super.visitInsn(Opcodes.POP);
            restoreAndInvoke(
                opcode, owner, callee, calleeDesc, isInterface, instance, receiverSlot,
                arguments, slots);
          }
          if (plan.returnValue) {
            checkReturnValue(plan.sinkKind, calleeDesc, cursor);
          }
        }

        /** Restores the parked receiver and arguments, then performs the original call. */
        private void restoreAndInvoke(
            int opcode,
            String owner,
            String callee,
            String calleeDesc,
            boolean isInterface,
            boolean instance,
            int receiverSlot,
            Type[] arguments,
            int[] slots) {
          if (instance) {
            super.visitVarInsn(Opcodes.ALOAD, receiverSlot);
          }
          for (int i = 0; i < arguments.length; i++) {
            super.visitVarInsn(loadOpcode(arguments[i]), slots[i]);
          }
          super.visitMethodInsn(opcode, owner, callee, calleeDesc, isInterface);
        }

        /** Pushes the zero value of the callee's return type, for a refused call. */
        private void emitZero(String calleeDesc) {
          Type returnType = Type.getReturnType(calleeDesc);
          switch (returnType.getSort()) {
            case Type.VOID:
              return;
            case Type.BOOLEAN:
            case Type.BYTE:
            case Type.CHAR:
            case Type.SHORT:
            case Type.INT:
              super.visitInsn(Opcodes.ICONST_0);
              return;
            case Type.LONG:
              super.visitInsn(Opcodes.LCONST_0);
              return;
            case Type.FLOAT:
              super.visitInsn(Opcodes.FCONST_0);
              return;
            case Type.DOUBLE:
              super.visitInsn(Opcodes.DCONST_0);
              return;
            default:
              super.visitInsn(Opcodes.ACONST_NULL);
          }
        }

        /**
         * Checks the value the call returned.
         *
         * <p>{@code cursor} is the first free slot after every parked argument, so a category-2
         * return (a {@code long} key, a {@code double} score) has room without touching a body
         * local. A {@code void} call has nothing to check and is skipped.
         */
        private void checkReturnValue(String sinkKind, String calleeDesc, int firstFree) {
          Type returnType = Type.getReturnType(calleeDesc);
          if (returnType.getSort() == Type.VOID) {
            return;
          }
          // [return] -> park -> [sinkKind, boxedReturn] -> check -> reload.
          super.visitVarInsn(returnType.getOpcode(Opcodes.ISTORE), firstFree);
          super.visitLdcInsn(sinkKind);
          super.visitInsn(Opcodes.ICONST_1);
          super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
          super.visitInsn(Opcodes.DUP);
          super.visitInsn(Opcodes.ICONST_0);
          super.visitVarInsn(returnType.getOpcode(Opcodes.ILOAD), firstFree);
          box(returnType);
          super.visitInsn(Opcodes.AASTORE);
          super.visitMethodInsn(Opcodes.INVOKESTATIC, TAINT_OWNER, "sink", SINK_DESCRIPTOR, false);
          super.visitInsn(Opcodes.POP);
          super.visitVarInsn(returnType.getOpcode(Opcodes.ILOAD), firstFree);
        }

        private boolean contains(int[] indexes, int value) {
          for (int index : indexes) {
            if (index == value) {
              return true;
            }
          }
          return false;
        }

        /** Pushes an int constant using the smallest legal instruction. */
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

        /** Boxes a primitive argument; a reference argument is already an Object. */
        private void box(Type type) {
          String owner;
          String descriptor;
          switch (type.getSort()) {
            case Type.BOOLEAN:
              owner = "java/lang/Boolean";
              descriptor = "(Z)Ljava/lang/Boolean;";
              break;
            case Type.CHAR:
              owner = "java/lang/Character";
              descriptor = "(C)Ljava/lang/Character;";
              break;
            case Type.BYTE:
              owner = "java/lang/Byte";
              descriptor = "(B)Ljava/lang/Byte;";
              break;
            case Type.SHORT:
              owner = "java/lang/Short";
              descriptor = "(S)Ljava/lang/Short;";
              break;
            case Type.INT:
              owner = "java/lang/Integer";
              descriptor = "(I)Ljava/lang/Integer;";
              break;
            case Type.FLOAT:
              owner = "java/lang/Float";
              descriptor = "(F)Ljava/lang/Float;";
              break;
            case Type.LONG:
              owner = "java/lang/Long";
              descriptor = "(J)Ljava/lang/Long;";
              break;
            case Type.DOUBLE:
              owner = "java/lang/Double";
              descriptor = "(D)Ljava/lang/Double;";
              break;
            default:
              return;
          }
          super.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "valueOf", descriptor, false);
        }
      };
    }

  }

  private static int storeOpcode(Type type) {
    switch (type.getSort()) {
      case Type.LONG:
        return Opcodes.LSTORE;
      case Type.FLOAT:
        return Opcodes.FSTORE;
      case Type.DOUBLE:
        return Opcodes.DSTORE;
      case Type.OBJECT:
      case Type.ARRAY:
        return Opcodes.ASTORE;
      default:
        return Opcodes.ISTORE;
    }
  }

  private static int loadOpcode(Type type) {
    switch (type.getSort()) {
      case Type.LONG:
        return Opcodes.LLOAD;
      case Type.FLOAT:
        return Opcodes.FLOAD;
      case Type.DOUBLE:
        return Opcodes.DLOAD;
      case Type.OBJECT:
      case Type.ARRAY:
        return Opcodes.ALOAD;
      default:
        return Opcodes.ILOAD;
    }
  }

  /** Slots taken by the enclosing method's parameters, receiver included. */
  private static int parameterSlots(int access, String descriptor) {
    int slots = (access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
    for (Type argument : Type.getArgumentTypes(descriptor)) {
      slots += argument.getSize();
    }
    return slots;
  }
}
