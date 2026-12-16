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
 * Reports every method call a selected method makes, before and after it returns.
 *
 * <p>This is jvm-sandbox's {@code CALL_*} event series (derived from Greys): inside a woven method,
 * each {@code invoke*} instruction gets a hook before the call and one after it, so a consumer sees
 * "this method called that one" and whether it returned or threw. It is what an RPC/DB trace is
 * built on, and it is different from the entry/exit advice — which sees the woven method, not what
 * it calls.
 *
 * <p>Only calls whose owner, name and descriptor a plan selects are reported; every other
 * instruction is left byte-for-byte as it was.
 *
 * <p><b>Hook protocols.</b> Two styles are supported:
 *
 * <ul>
 *   <li>{@link Style#THIN} — {@code before(owner, desc)}, {@code after()}, {@code throw(t)}. The
 *       historical shape; the after hook gets no timing and the before hook no name.
 *   <li>{@link Style#FULL} — {@code before(owner, name, desc)}, {@code after(owner, name, desc,
 *       nanoTime)}, {@code throw(owner, name, desc, t)}. This is what a trace needs: the callee's
 *       exact identity, the elapsed time, and the exception that actually left it.
 * </ul>
 *
 * <p><b>Emitting correctness.</b> The after hook is emitted as a try/catch around the call, because
 * an {@code invoke} that throws must not skip the report. A returned value is parked past the
 * method's own locals while the after hook runs, because a report that drops the value on the
 * ground cannot hand it back to the caller's instruction stream. The caught Throwable is parked too:
 * the hook consumes it, and a bare {@code ATHROW} afterwards would find an empty stack.
 *
 * <p><b>Frames.</b> The original method's frames are kept (they are only skipped by the pre-read
 * pass that learns the local count) and the writer recomputes them for the methods it actually
 * touched. A first pass that stripped frames and a second that expanded them made ASM emit frames
 * for methods this adapter never rewrote, with locals it did not know about.
 *
 * @since 1.0.0
 */
public final class CallWeaver {

  /** Which hook signatures a plan's hooks have. */
  public enum Style {
    /** {@code before(owner, desc)}, {@code after()}, {@code throw(t)}. */
    THIN,
    /**
     * {@code before(owner, name, desc)}, {@code after(owner, name, desc, nanos)},
     * {@code throw(owner, name, desc, t)}.
     */
    FULL
  }

  /**
   * One callee to report calls to.
   *
   * @param calleeOwner the callee's internal name ({@code java/lang/System}), or null for any
   * @param calleeName the callee's method name, or null for any
   * @param calleeDescriptor the callee's JVM descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param beforeHook the hook called just before the invocation
   * @param afterHook the hook called just after it returns
   * @param throwHook the hook called when it throws, or null to omit
   * @param style the hook signatures
   */
  public static final class Plan {
    private final String calleeOwner;
    private final String calleeName;
    private final String calleeDescriptor;
    private final String hookOwner;
    private final String beforeHook;
    private final String afterHook;
    private final String throwHook;
    private final Style style;

    /**
     * Creates a thin-style plan (the historical signature).
     *
     * @param calleeOwner the callee owner, or null for any
     * @param calleeName the callee name, or null for any
     * @param hookOwner the hook holder's internal name
     * @param beforeHook the before hook
     * @param afterHook the after hook
     * @param throwHook the throw hook, or null
     */
    public Plan(
        String calleeOwner,
        String calleeName,
        String hookOwner,
        String beforeHook,
        String afterHook,
        String throwHook) {
      this(calleeOwner, calleeName, null, hookOwner, beforeHook, afterHook, throwHook, Style.THIN);
    }

    /**
     * Creates a plan with an explicit descriptor match and hook style.
     *
     * @param calleeOwner the callee owner, or null for any
     * @param calleeName the callee name, or null for any
     * @param calleeDescriptor the callee descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param beforeHook the before hook
     * @param afterHook the after hook
     * @param throwHook the throw hook, or null
     * @param style the hook signatures
     */
    public Plan(
        String calleeOwner,
        String calleeName,
        String calleeDescriptor,
        String hookOwner,
        String beforeHook,
        String afterHook,
        String throwHook,
        Style style) {
      this.calleeOwner = calleeOwner;
      this.calleeName = calleeName;
      this.calleeDescriptor = calleeDescriptor;
      this.hookOwner = hookOwner;
      this.beforeHook = beforeHook;
      this.afterHook = afterHook;
      this.throwHook = throwHook;
      this.style = style;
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
   * One method to watch for calls.
   *
   * @param methodName the weaving method's name, or null for every method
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

    /**
     * A target that selects every method in the class.
     *
     * @return the wildcard target
     */
    public static Target allMethods() {
      return new Target(null, null);
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private CallWeaver() {}

  /**
   * Instruments the target methods to report the planned calls.
   *
   * @param classFile the original bytes
   * @param targets the methods whose calls are reported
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
    // Pre-read each method's real local count so the parked return value starts past every body
    // local. Guessing it from the parameter slots is wrong the moment a method has any local of
    // its own — a probe-instrumented or jacoco-instrumented body routinely does (the jacoco probe
    // array sits in a low slot), and a guess that lands on such a slot makes the parked value and
    // the body's own local alias, which the verifier rejects as a type mismatch.
    final java.util.Map<String, Integer> locals = new java.util.HashMap<>();
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          @Override
          public MethodVisitor visitMethod(
              int a, String n, String d, String s2, String[] e) {
            final String key = n + d;
            return new MethodVisitor(Opcodes.ASM9) {
              @Override
              public void visitMaxs(int maxStack, int localsCount) {
                locals.put(key, localsCount);
              }
            };
          }
        },
        ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
    Adapter adapter = new Adapter(writer, targets, plans, locals);
    // Frames are left in place; the writer recomputes them only for the methods this adapter
    // rewrites, and a method it leaves alone keeps the frames it came with.
    reader.accept(adapter, ClassReader.EXPAND_FRAMES);
    return adapter.wovenAnything ? writer.toByteArray() : classFile;
  }

  /** Wraps each selected invocation with the before/after hooks. */
  private static final class Adapter extends ClassVisitor {
    private final List<Target> targets;
    private final List<Plan> plans;
    private final java.util.Map<String, Integer> locals;
    boolean wovenAnything;

    Adapter(
        ClassVisitor next,
        List<Target> targets,
        List<Plan> plans,
        java.util.Map<String, Integer> locals) {
      super(Opcodes.ASM9, next);
      this.targets = targets;
      this.plans = plans;
      this.locals = locals;
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor next = super.visitMethod(access, name, descriptor, signature, exceptions);
      if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
        return next;
      }
      // A constructor's super()/this() call must not be wrapped: the receiver is uninitialized
      // before it, and the verifier rejects any use of `this` — which the hook's target argument
      // would be — on that path. A class initializer has no body semantics to observe either.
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
      final String methodKey = name + descriptor;
      final int fallbackBase = parameterSlots(descriptor);
      return new MethodVisitor(Opcodes.ASM9, next) {
        /**
         * The first slot past every local the original body uses.
         *
         * <p>The returned value and the caught Throwable are parked here while the hooks run. It
         * comes from the prepass's max-locals count for this method, so the code never has to
         * guess the body's own local usage — and a return value is never written into a slot the
         * body reads as another type.
         */
        private int tempSlot = -1;

        private int parkedBase() {
          if (tempSlot < 0) {
            Integer known = locals.get(methodKey);
            // The prepass covers every method; the parameter-derived fallback only stands when a
            // class file omitted the local count entirely (a pathological input).
            tempSlot = known != null ? known : fallbackBase;
          }
          return tempSlot;
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
          // Two extra locals for the parked value and the caught Throwable, two for the FULL
          // style's start timestamp (a long occupies a slot pair). Declaring them explicitly is
          // required: COMPUTE_FRAMES recomputes frames but only the maxLocals the visitor reports.
          super.visitMaxs(maxStack, Math.max(maxLocals, parkedBase() + 6));
        }

        /**
         * True while the adapter is emitting its own instructions, so a call the adapter itself
         * emits (the {@code System.nanoTime} that times a callee) is not itself woven — which would
         * emit another timing call, another hook, and recurse until the stack overflows.
         */
        private boolean emitting;

        @Override
        public void visitMethodInsn(
            int opcode, String owner, String callee, String calleeDesc, boolean isInterface) {
          if (emitting) {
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
            emitReport(plan, opcode, owner, callee, calleeDesc, isInterface);
          } finally {
            emitting = false;
          }
        }

        /** Emits the before/try/after wrapper around one selected call. */
        private void emitReport(
            Plan plan, int opcode, String owner, String callee, String calleeDesc,
            boolean isInterface) {
          // Each call site needs its own labels: a shared handler would be emitted once and any
          // later call jumping to it would land after its body, which the verifier rejects.
          int base = parkedBase();
          Label start = new Label();
          Label end = new Label();
          super.visitLabel(start);
          pushIdentity(this, plan, owner, callee, calleeDesc);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC, plan.hookOwner, plan.beforeHook, beforeDescriptor(plan), false);
          // The start timestamp is taken after the before hook, so the hook's own cost is not
          // attributed to the callee; a long start time occupies a slot pair.
          int startSlot = -1;
          if (plan.style == Style.FULL) {
            startSlot = base + 2;
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC, "java/lang/System", "nanoTime", "()J", false);
            super.visitVarInsn(Opcodes.LSTORE, startSlot);
          }
          super.visitMethodInsn(opcode, owner, callee, calleeDesc, isInterface);
          // tryEnd sits immediately after the call: the after hook belongs to the normal path, and
          // a success must not be reported through the throw handler.
          super.visitLabel(end);
          Type returnType = Type.getReturnType(calleeDesc);
          if (returnType.getSort() != Type.VOID) {
            super.visitVarInsn(returnType.getOpcode(Opcodes.ISTORE), base);
          }
          if (plan.throwHook != null) {
            Label resume = new Label();
            super.visitJumpInsn(Opcodes.GOTO, resume);
            Label handler = new Label();
            super.visitTryCatchBlock(start, end, handler, "java/lang/Throwable");
            super.visitLabel(handler);
            // The handler arrives with the Throwable on the stack; the hook consumes it, so it is
            // parked and reloaded for both the call and the re-throw.
            int thrownSlot = base + 1;
            super.visitVarInsn(Opcodes.ASTORE, thrownSlot);
            pushIdentity(this, plan, owner, callee, calleeDesc);
            super.visitVarInsn(Opcodes.ALOAD, thrownSlot);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC, plan.hookOwner, plan.throwHook, throwDescriptor(plan), false);
            super.visitVarInsn(Opcodes.ALOAD, thrownSlot);
            super.visitInsn(Opcodes.ATHROW);
            super.visitLabel(resume);
          }
          // The normal path: the value (if any) is parked, the hook runs, the value is restored
          // under whatever frame the caller's next instruction expects.
          if (plan.style == Style.FULL) {
            pushIdentity(this, plan, owner, callee, calleeDesc);
            pushElapsed(this, startSlot);
          }
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC, plan.hookOwner, plan.afterHook, afterDescriptor(plan), false);
          if (returnType.getSort() != Type.VOID) {
            super.visitVarInsn(returnType.getOpcode(Opcodes.ILOAD), base);
          }
        }
      };
    }

  }

  /** Pushes the callee identity a hook receives ({@code owner, desc} thin / {@code owner, name, desc} full). */
  private static void pushIdentity(
      MethodVisitor mv, Plan plan, String owner, String name, String desc) {
    mv.visitLdcInsn(owner);
    if (plan.style == Style.FULL) {
      mv.visitLdcInsn(name);
    }
    mv.visitLdcInsn(desc);
  }

  /** Pushes {@code System.nanoTime() - start} as the elapsed nanoseconds. */
  private static void pushElapsed(MethodVisitor mv, int startSlot) {
    mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "nanoTime", "()J", false);
    mv.visitVarInsn(Opcodes.LLOAD, startSlot);
    mv.visitInsn(Opcodes.LSUB);
  }

  private static String beforeDescriptor(Plan plan) {
    return plan.style == Style.FULL
        ? "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V"
        : "(Ljava/lang/String;Ljava/lang/String;)V";
  }

  private static String afterDescriptor(Plan plan) {
    return plan.style == Style.FULL
        ? "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;J)V"
        : "()V";
  }

  private static String throwDescriptor(Plan plan) {
    return plan.style == Style.FULL
        ? "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Throwable;)V"
        : "(Ljava/lang/Throwable;)V";
  }

  /** Slots taken by the parameters of the descriptor, receiver excluded. */
  private static int parameterSlots(String descriptor) {
    int slots = 0;
    for (Type argument : Type.getArgumentTypes(descriptor)) {
      slots += argument.getSize();
    }
    return slots;
  }
}
