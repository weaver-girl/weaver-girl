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
 * Reports the value a selected call returns, captured at the <em>call site</em>.
 *
 * <p>Companion to {@link CallArgsWeaver}: together they observe a JDK call's data flow through the
 * caller's stack, without weaving the (unweavable) {@code java.*} callee. Before the call the
 * arguments are visible ({@code CallArgsWeaver}); after it the returned value is. For a taint engine
 * this is the propagation edge from {@code String.substring}/{@code StringBuilder.toString}/a
 * collection getter back into the calling method.
 *
 * <p>The returned value is parked past the method's own locals while the hook runs, then restored,
 * so the caller's instruction stream sees exactly what the callee returned. Primitive returns are
 * boxed by declared type; a {@code void} call reports {@code null}. Constructor invocations are
 * skipped for the same reason as in {@code CallArgsWeaver}.
 *
 * @since 1.0.0
 */
public final class CallReturnWeaver {

  /**
   * One callee whose return values are reported.
   *
   * @param calleeOwner the callee's internal name, or null for any
   * @param calleeName the callee's method name, or null for any
   * @param calleeDescriptor the callee's JVM descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param hookName the hook called after the invocation, descriptor {@code
   *     (Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)V}: callee owner,
   *     name, descriptor, and the boxed return value (null for void)
   * @param throwHook the hook called when the invocation throws instead, or null to omit
   */
  public static final class Plan {
    private final String calleeOwner;
    private final String calleeName;
    private final String calleeDescriptor;
    private final String hookOwner;
    private final String hookName;
    private final String throwHook;

    /**
     * Creates a plan that reports only the return value.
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
      this(calleeOwner, calleeName, calleeDescriptor, hookOwner, hookName, null);
    }

    /**
     * Creates a plan that also reports a throw out of the callee.
     *
     * <p>The throw hook is {@code (Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;
     * Ljava/lang/Throwable;)V}: callee owner, name, descriptor and the throwable. It is emitted as
     * a try/catch around the invocation, so the normal path pays only a frame entry; the throwable
     * is caught, reported and re-thrown unchanged.
     *
     * @param calleeOwner the callee owner, or null for any
     * @param calleeName the callee name, or null for any
     * @param calleeDescriptor the callee descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param hookName the hook name
     * @param throwHook the throw hook name, or null
     */
    public Plan(
        String calleeOwner,
        String calleeName,
        String calleeDescriptor,
        String hookOwner,
        String hookName,
        String throwHook) {
      this.calleeOwner = calleeOwner;
      this.calleeName = calleeName;
      this.calleeDescriptor = calleeDescriptor;
      this.hookOwner = hookOwner;
      this.hookName = hookName;
      this.throwHook = throwHook;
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

    /**
     * The callee's internal owner name, or null for any.
     *
     * @return the owner
     * @since 1.1.0
     */
    public String calleeOwner() {
      return calleeOwner;
    }

    /**
     * The callee's method name, or null for any.
     *
     * @return the name
     * @since 1.1.0
     */
    public String calleeName() {
      return calleeName;
    }

    /**
     * The callee's JVM descriptor, or null for any.
     *
     * @return the descriptor
     * @since 1.1.0
     */
    public String calleeDescriptor() {
      return calleeDescriptor;
    }
  }

  /**
   * One method whose call-site return values are reported.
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

  private CallReturnWeaver() {}

  /**
   * Instruments the target methods to report the planned calls' return values.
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
    // Pre-read each method's local count so the parked value starts past every body local.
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

  /** Wraps each selected invocation with a return-value report. */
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

        /**
         * The caller's own exception table, and the rule for a call inside it.
         *
         * <p>A method's exception table is probed in declaration order, so a catch the compiler
         * emitted for the caller (its own {@code try}) wins over any entry this weaver adds. An
         * entry added during {@code visitMethodInsn} therefore never sees a throw the caller
         * handles — but reordering our entry ahead of theirs would make the caller's handler dead
         * code, which changes the program. So the hook reports a throw that <em>escapes</em> every
         * caller handler covering that call, which is exactly the throw a trace needs to attribute
         * to a failing call; one the caller handles is already visible as the caller's own CATCH.
         *
         * <p>The check is per call site, not per method: a method with a {@code try} around one
         * statement must still report a throw from a call outside that {@code try}. The compiler
         * emits the table before the code, so the ranges are known before any instruction.
         */
        /**
         * How many of the caller's own exception ranges the current instruction is inside.
         *
         * <p>ASM visits labels in bytecode order, so entering a range's start label and leaving at
         * its end label is an interval count: positive means the instruction is inside a
         * {@code try} of the caller's own, whose handler would therefore catch a throw before the
         * entry this weaver adds ever runs.
         */
        private int insideCallerTry;
        private final java.util.Set<Label> rangeStarts = java.util.Collections.newSetFromMap(
            new java.util.IdentityHashMap<Label, Boolean>());
        private final java.util.Set<Label> rangeEnds = java.util.Collections.newSetFromMap(
            new java.util.IdentityHashMap<Label, Boolean>());

        @Override
        public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
          rangeStarts.add(start);
          rangeEnds.add(end);
          super.visitTryCatchBlock(start, end, handler, type);
        }

        @Override
        public void visitLabel(Label label) {
          if (rangeEnds.contains(label)) {
            insideCallerTry--;
          }
          if (rangeStarts.contains(label)) {
            insideCallerTry++;
          }
          super.visitLabel(label);
        }

        @Override
        public void visitMethodInsn(
            int opcode, String owner, String callee, String calleeDesc, boolean isInterface) {
          if (emitting
              || (opcode == Opcodes.INVOKESPECIAL && "<init>".equals(callee))) {
            super.visitMethodInsn(opcode, owner, callee, calleeDesc, isInterface);
            return;
          }
          if (isEngineEmittedCall(owner, callee)) {
            // The engine's own boxing is not an application call site.
            super.visitMethodInsn(opcode, owner, callee, calleeDesc, isInterface);
            return;
          }
          Plan plan = null;
          for (int i = 0; i < plans.size(); i++) {
            Plan candidate = plans.get(i);
            if (candidate.hookOwner != null && candidate.hookOwner.equals(owner)) {
              continue;
            }
            if (candidate.selects(owner, callee, calleeDesc)) {
              plan = candidate;
              break;
            }
          }
          if (plan == null) {
            super.visitMethodInsn(opcode, owner, callee, calleeDesc, isInterface);
            return;
          }
          emitting = true;
          try {
            emitReport(plan, opcode, owner, callee, calleeDesc, isInterface);
          } finally {
            emitting = false;
          }
        }

        /**
         * The first slot past the body's own locals, where the return value and the caught
         * Throwable park. Resolved once the method's local count is known and kept here so
         * {@link #visitMaxs}, which runs at the end, can declare the two extra slots.
         */
        private int parkedBase = -1;

        private int parkedBase() {
          if (parkedBase < 0) {
            parkedBase =
                maxLocals.containsKey(methodKey) ? maxLocals.get(methodKey) : fallbackBase;
          }
          return parkedBase;
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
          // COMPUTE_FRAMES recomputes the frames but only the visitor-reported maxLocals, so the
          // parked return value and throwable must be declared explicitly.
          super.visitMaxs(maxStack, Math.max(maxLocals, parkedBase() + 2));
        }

        /** Runs the call, parks its value, reports it, then restores the value. */
        private void emitReport(
            Plan plan, int opcode, String owner, String callee, String calleeDesc,
            boolean isInterface) {
          int base = parkedBase();
          Type returnType = Type.getReturnType(calleeDesc);
          boolean value = returnType.getSort() != Type.VOID;
          if (plan.throwHook != null && insideCallerTry <= 0) {
            // Wrap the invocation so a throw is reported before it propagates. The normal path
            // costs one try/catch frame entry and one synthetic jump; only a throw runs a hook.
            Label callStart = new Label();
            Label callEnd = new Label();
            Label handler = new Label();
            Label resume = new Label();
            super.visitLabel(callStart);
            super.visitMethodInsn(opcode, owner, callee, calleeDesc, isInterface);
            super.visitLabel(callEnd);
            super.visitJumpInsn(Opcodes.GOTO, resume);
            super.visitTryCatchBlock(callStart, callEnd, handler, "java/lang/Throwable");
            super.visitLabel(handler);
            // The handler arrives with the Throwable on the stack; park it past the body locals,
            // report it, and re-throw the same instance so the caller sees the original one.
            int thrownSlot = base + 1;
            super.visitVarInsn(Opcodes.ASTORE, thrownSlot);
            super.visitLdcInsn(owner);
            super.visitLdcInsn(callee);
            super.visitLdcInsn(calleeDesc);
            super.visitVarInsn(Opcodes.ALOAD, thrownSlot);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                plan.hookOwner,
                plan.throwHook,
                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Throwable;)V",
                false);
            super.visitVarInsn(Opcodes.ALOAD, thrownSlot);
            super.visitInsn(Opcodes.ATHROW);
            super.visitLabel(resume);
          } else {
            super.visitMethodInsn(opcode, owner, callee, calleeDesc, isInterface);
          }
          if (value) {
            super.visitVarInsn(storeOpcode(returnType), base);
          }
          super.visitLdcInsn(owner);
          super.visitLdcInsn(callee);
          super.visitLdcInsn(calleeDesc);
          if (value) {
            super.visitVarInsn(loadOpcode(returnType), base);
            box(returnType);
          } else {
            super.visitInsn(Opcodes.ACONST_NULL);
          }
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              plan.hookOwner,
              plan.hookName,
              "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)V",
              false);
          if (value) {
            super.visitVarInsn(loadOpcode(returnType), base);
          }
        }

        /** Boxes a primitive return value; a reference value is already an Object. */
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
