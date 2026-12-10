package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Reports the arguments of selected method calls, captured at the <em>call site</em>.
 *
 * <p>This is the answer to a real ceiling: a JDK method ({@code Integer.parseInt}, {@code
 * Runtime.exec}, a {@code String} method…) lives in {@code java.*} and can never be woven, so a
 * method-entry hook on it is impossible. Yet the arguments are right there on the caller's operand
 * stack before the {@code invoke}. A pure-ASM pass can park every argument into scratch locals,
 * rebuild them as an {@code Object[]}, report, reload the originals, and let the call proceed
 * unchanged. That makes a sink visible without touching the sink's class — the primitive behind
 * call-site taint at a JDK sink.
 *
 * <p>Primitive arguments are boxed according to their declared type; reference arguments pass
 * through unchanged.
 *
 * <p>A constructor invocation ({@code invokespecial <init>}) is reported only when the plan names
 * {@code <init>} explicitly — a wildcard plan does not start reporting every allocation. This is the
 * one way {@code new File(userInput)} / {@code new ProcessBuilder(command)} argument values become
 * visible without weaving the JDK sink's class. The receiver cannot be parked (it is uninitialized
 * until the constructor runs), so it is left on the stack while the arguments are parked and
 * restored on top of it; an uninitialized value sitting below the call's arguments is legal — the
 * same shape javac emits for {@code new A(new B())}.
 *
 * <p>{@code invokedynamic} sites are reported the same way, with the bootstrap owner as the callee
 * owner, the call-site name and descriptor as the callee name and descriptor, and the site's
 * <em>dynamic</em> arguments as the report. Those are the runtime values — a lambda's captured
 * variables, a string concatenation's operands — which the bootstrap-argument hook of {@code
 * IndifiedCallWeaver} cannot see (it reports the site's static recipe instead).
 *
 * <p>The report is emitted with an {@code emitting} guard so the hook call itself is never treated
 * as a call site to report (a wildcard plan would otherwise recurse).
 *
 * @since 1.0.0
 */
public final class CallArgsWeaver {

  /**
   * One callee whose call sites are reported.
   *
   * @param calleeOwner the callee's internal name ({@code java/lang/Integer}), or null for any
   * @param calleeName the callee's method name, or null for any; {@code <init>} opts this plan in
   *     to constructor call sites (a null name never matches a constructor)
   * @param calleeDescriptor the callee's JVM descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param hookName the hook called before the invocation, descriptor {@code
   *     (Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)V}: callee owner,
   *     name, descriptor, and the boxed arguments
   */
  public static final class Plan {
    private final String calleeOwner;
    private final String calleeName;
    private final String calleeDescriptor;
    private final String hookOwner;
    private final String hookName;

    /**
     * Creates a plan.
     *
     * @param calleeOwner the callee owner, or null for any
     * @param calleeName the callee name, or null for any
     * @param calleeDescriptor the callee descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param hookName the hook name
     */
    public Plan(
        String calleeOwner,
        String calleeName,
        String calleeDescriptor,
        String hookOwner,
        String hookName) {
      this.calleeOwner = calleeOwner;
      this.calleeName = calleeName;
      this.calleeDescriptor = calleeDescriptor;
      this.hookOwner = hookOwner;
      this.hookName = hookName;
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

    /** Whether this plan opted in to constructor call sites by naming {@code <init>}. */
    boolean coversConstructors() {
      return "<init>".equals(calleeName);
    }
  }

  /**
   * One method whose call sites are reported.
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


  /**
   * Whether a call is one the engine itself emitted rather than one the application wrote.
   *
   * <p>Two shapes. First, the boxing/unboxing an instruction weaver emits when it reports a value;
   * a wildcard call-site plan would otherwise report every intercepted instruction as three extra
   * "application calls". Second, any call whose owner is inside the agent's own namespace: the
   * extra weavers chain, so the second weaver to run sees the first one's emitted hook invocation,
   * and a probe must never be told the application called the agent.
   *
   * @param owner the callee's internal name
   * @param name the callee's method name
   * @return true when the call belongs to the instrumentation, not the application
   */
  static boolean isEngineEmittedCall(String owner, String name) {
    if (owner == null) {
      return false;
    }
    if (owner.startsWith("com/github/cc11001100/weavergirl/")) {
      return true;
    }
    boolean wrapper =
        "java/lang/Integer".equals(owner)
            || "java/lang/Long".equals(owner)
            || "java/lang/Float".equals(owner)
            || "java/lang/Double".equals(owner)
            || "java/lang/Boolean".equals(owner)
            || "java/lang/Byte".equals(owner)
            || "java/lang/Short".equals(owner)
            || "java/lang/Character".equals(owner);
    return wrapper && ("valueOf".equals(name) || (name != null && name.endsWith("Value")));
  }

  private CallArgsWeaver() {}

  /**
   * Instruments the target methods to report the planned calls' arguments.
   *
   * @param classFile the original bytes
   * @param targets the methods whose call sites are reported
   * @param plans the callees to report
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
            // Read the hierarchy from class files, never load: a related pair (a Throwable and its
            // subclass) merged to Object is rejected by the verifier where the code relies on the
            // narrower type, and a class being defined cannot be looked up at all.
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

  /** Wraps each selected invocation with an argument report. */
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
      if ("<init>".equals(name) || "<clinit>".equals(name)) {
        return next;
      }
      boolean selected = false;
      for (int i = 0; i < targets.size(); i++) {
        if (targets.get(i).selects(name, descriptor)) {
          selected = true;
          break;
        }
      }
      if (!selected) {
        return next;
      }
      wovenAnything = true;
      final int fallbackBase = parameterSlots(access, descriptor);
      final String methodKey = name + descriptor;
      return new MethodVisitor(Opcodes.ASM9, next) {
        /** True while emitting our own instructions, so the hook call is not itself reported. */
        private boolean emitting;

        @Override
        public void visitMethodInsn(
            int opcode, String owner, String callee, String calleeDesc, boolean isInterface) {
          if (emitting) {
            super.visitMethodInsn(opcode, owner, callee, calleeDesc, isInterface);
            return;
          }
          boolean isConstructor =
              opcode == Opcodes.INVOKESPECIAL && "<init>".equals(callee);
          if (isEngineEmittedCall(owner, callee)) {
            // The engine's own boxing is not an application call site.
            super.visitMethodInsn(opcode, owner, callee, calleeDesc, isInterface);
            return;
          }
          Plan plan = null;
          for (int i = 0; i < plans.size(); i++) {
            Plan candidate = plans.get(i);
            // Never report a call the weaver itself emits: the hook landing point is the
            // engine's, not the application's. A wildcard plan would otherwise report every
            // other probe's hook invocation.
            if (candidate.hookOwner != null && candidate.hookOwner.equals(owner)) {
              continue;
            }
            if (candidate.selects(owner, callee, calleeDesc)) {
              plan = candidate;
              break;
            }
          }
          if (plan == null || (isConstructor && !plan.coversConstructors())) {
            super.visitMethodInsn(opcode, owner, callee, calleeDesc, isInterface);
            return;
          }
          emitting = true;
          try {
            emitReport(plan, opcode, owner, callee, calleeDesc, isInterface, null, null);
          } finally {
            emitting = false;
          }
        }

        @Override
        public void visitInvokeDynamicInsn(
            String name, String descriptor, Handle bootstrap, Object... arguments) {
          if (emitting) {
            super.visitInvokeDynamicInsn(name, descriptor, bootstrap, arguments);
            return;
          }
          // An invokedynamic is a call site too: the bootstrap owner is the "callee" owner, and the
          // site's dynamic arguments are the runtime values (captured lambda variables, concat
          // operands). Its descriptor describes exactly those stack operands.
          Plan plan = null;
          for (int i = 0; i < plans.size(); i++) {
            if (plans.get(i).selects(bootstrap.getOwner(), name, descriptor)) {
              plan = plans.get(i);
              break;
            }
          }
          if (plan == null) {
            super.visitInvokeDynamicInsn(name, descriptor, bootstrap, arguments);
            return;
          }
          emitting = true;
          try {
            emitReport(
                plan, -1, bootstrap.getOwner(), name, descriptor, false, bootstrap, arguments);
          } finally {
            emitting = false;
          }
        }

        /** Parks the arguments, reports them as an Object[], restores them, then invokes. */
        private void emitReport(
            Plan plan,
            int opcode,
            String owner,
            String callee,
            String calleeDesc,
            boolean isInterface,
            Handle bootstrap,
            Object[] bootstrapArguments) {
          Type[] arguments = Type.getArgumentTypes(calleeDesc);
          boolean indy = bootstrap != null;
          boolean constructor = opcode == Opcodes.INVOKESPECIAL && "<init>".equals(callee);
          // A constructor's receiver is uninitialized: it stays on the stack untouched while the
          // arguments (which are initialized) are parked and reported above it. An invokedynamic
          // has no receiver at all — only its dynamic arguments are on the stack.
          boolean instance = !indy && opcode != Opcodes.INVOKESTATIC && !constructor;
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
          super.visitLdcInsn(owner);
          super.visitLdcInsn(callee);
          super.visitLdcInsn(calleeDesc);
          pushInt(arguments.length);
          super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
          for (int i = 0; i < arguments.length; i++) {
            super.visitInsn(Opcodes.DUP);
            pushInt(i);
            super.visitVarInsn(loadOpcode(arguments[i]), slots[i]);
            box(arguments[i]);
            super.visitInsn(Opcodes.AASTORE);
          }
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              plan.hookOwner,
              plan.hookName,
              "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)V",
              false);
          if (instance) {
            super.visitVarInsn(Opcodes.ALOAD, receiverSlot);
          }
          for (int i = 0; i < arguments.length; i++) {
            super.visitVarInsn(loadOpcode(arguments[i]), slots[i]);
          }
          if (bootstrap != null) {
            super.visitInvokeDynamicInsn(callee, calleeDesc, bootstrap, bootstrapArguments);
          } else {
            super.visitMethodInsn(opcode, owner, callee, calleeDesc, isInterface);
          }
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
