package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Observes monitor acquisition and release — the primitive behind lock contention analysis.
 *
 * <p>Two shapes, and the second is the one that needs bytecode rewriting at all:
 *
 * <ul>
 *   <li>A method body that contains {@code monitorenter}/{@code monitorexit} (a {@code
 *       synchronized} block). Each instruction is preceded by a hook that receives the monitor
 *       object, then the instruction runs unchanged. The monitor stays exactly where the compiler
 *       put it.
 *   <li>A method declared {@code ACC_SYNCHRONIZED}. Its monitor is entered by the JVM <em>before
 *       the first bytecode instruction</em> and released after the last return, so there is no
 *       instruction to hook. The weave replaces the flag with an explicit {@code monitorenter} at
 *       the start, a {@code monitorexit} after the body's normal exit, and a handler that releases
 *       it on an exceptional exit — the shape a synchronized <em>block</em> covering the whole
 *       body would have. That is the only way to see a synchronized method's lock at all.
 * </ul>
 *
 * <p><b>Only safe on the definition path for a flag change.</b> Clearing {@code
 * ACC_SYNCHRONIZED} is a method-modifier change, so the JVM rejects it in a retransform: the
 * synchronized-method part must run while the class is still being defined. The block-level
 * {@code monitorenter}/{@code monitorexit} hook IS retransform-safe — it observes an existing
 * monitor, it does not add one.
 *
 * @since 1.0.0
 */
public final class MonitorWeaver {

  /**
   * One method whose monitors are observed.
   *
   * @param methodName the method name, or null for every method
   * @param methodDescriptor the descriptor, or null for any
   * @param hookOwner the internal name of the hook holder
   * @param beforeEnter the hook called before {@code monitorenter}, taking the monitor object
   * @param afterExit the hook called after {@code monitorexit}, taking no argument (the object was
   *     consumed by the instruction)
   * @param unwrapSynchronized whether an {@code ACC_SYNCHRONIZED} method's flag is converted to an
   *     explicit monitor sequence, so its lock becomes observable
   */
  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final String beforeEnter;
    private final String afterExit;
    private final boolean unwrapSynchronized;

    /**
     * Creates a plan.
     *
     * @param methodName the method name, or null for any
     * @param methodDescriptor the descriptor, or null for any
     * @param hookOwner the hook holder's internal name
     * @param beforeEnter the pre-monitorenter hook name
     * @param afterExit the post-monitorexit hook name
     * @param unwrapSynchronized true to convert a synchronized method's flag
     */
    public Plan(
        String methodName,
        String methodDescriptor,
        String hookOwner,
        String beforeEnter,
        String afterExit,
        boolean unwrapSynchronized) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.beforeEnter = beforeEnter;
      this.afterExit = afterExit;
      this.unwrapSynchronized = unwrapSynchronized;
    }

    boolean selects(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private MonitorWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the methods whose monitors are observed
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
    Adapter adapter = new Adapter(writer, plans);
    // EXPAND_FRAMES so the writer rebuilds a consistent StackMapTable after an inserted monitor
    // sequence and its handler.
    reader.accept(adapter, ClassReader.EXPAND_FRAMES);
    return adapter.wovenAnything ? writer.toByteArray() : classFile;
  }

  /** Emits the hooks and, for a synchronized method, the explicit monitor sequence. */
  private static final class Adapter extends ClassVisitor {
    private final List<Plan> plans;
    /** The class being woven; the synchronized-method sequence needs it for a static monitor. */
    private String owner = "";
    boolean wovenAnything;

    Adapter(ClassVisitor next, List<Plan> plans) {
      super(Opcodes.ASM9, next);
      this.plans = plans;
    }

    @Override
    public void visit(
        int version, int access, String name, String signature, String superName, String[] itf) {
      this.owner = name;
      super.visit(version, access, name, signature, superName, itf);
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      Plan selected = null;
      for (int i = 0; i < plans.size(); i++) {
        if (plans.get(i).selects(name, descriptor)) {
          selected = plans.get(i);
          break;
        }
      }
      if (selected == null || (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
        return super.visitMethod(access, name, descriptor, signature, exceptions);
      }
      Plan plan = selected;
      boolean unwrap =
          plan.unwrapSynchronized
              && (access & Opcodes.ACC_SYNCHRONIZED) != 0
              && !"<clinit>".equals(name);
      if (unwrap) {
        wovenAnything = true;
        int clearedAccess = access & ~Opcodes.ACC_SYNCHRONIZED;
        MethodVisitor next =
            super.visitMethod(clearedAccess, name, descriptor, signature, exceptions);
        return new SynchronizedMethodVisitor(
            next, plan, (access & Opcodes.ACC_STATIC) != 0, owner, descriptor);
      }
      MethodVisitor next = super.visitMethod(access, name, descriptor, signature, exceptions);
      // A method with no monitorenter/monitorexit has nothing for the block hooks to observe; the
      // visitor reports whether it found any, and only then does this class count as woven.
      return new BlockMonitorVisitor(next, plan, this);
    }
  }

  /** Hooks {@code monitorenter}/{@code monitorexit} in a method that may also have other code. */
  private static final class BlockMonitorVisitor extends MethodVisitor {
    private final Plan plan;
    private final Adapter adapter;
    private boolean found;

    BlockMonitorVisitor(MethodVisitor next, Plan plan, Adapter adapter) {
      super(Opcodes.ASM9, next);
      this.plan = plan;
      this.adapter = adapter;
    }

    @Override
    public void visitInsn(int opcode) {
      if (opcode == Opcodes.MONITORENTER || opcode == Opcodes.MONITOREXIT) {
        if (!found) {
          found = true;
          adapter.wovenAnything = true;
        }
      }
      if (opcode == Opcodes.MONITORENTER) {
        // The object ref is on the stack. `dup` leaves one copy for the hook and one for the
        // instruction, so the monitor is exactly the one the compiler chose.
        super.visitInsn(Opcodes.DUP);
        super.visitMethodInsn(
            Opcodes.INVOKESTATIC, plan.hookOwner, plan.beforeEnter,
            "(Ljava/lang/Object;)V", false);
      }
      super.visitInsn(opcode);
      if (opcode == Opcodes.MONITOREXIT) {
        // After monitorexit the ref is gone (it was consumed), so the post-exit hook takes no
        // object. A hook that needs the object records it on the pre-enter side.
        super.visitMethodInsn(
            Opcodes.INVOKESTATIC, plan.hookOwner, plan.afterExit, "()V", false);
      }
    }
  }

  /**
   * Converts a {@code ACC_SYNCHRONIZED} method into an explicit monitor sequence.
   *
   * <pre>
   *   monitor = (static ? DeclaringClass.class : this);
   *   hookEnter(monitor);
   *   monitorenter(monitor);
   *   try {
   *     body; ... return v
   *   } catch (Throwable t) {
   *     hookExit(); monitorexit(monitor); throw t
   *   }
   *   // every return is preceded by:
   *   hookExit(); monitorexit(monitor)
   * </pre>
   *
   * <p>The monitor is recomputed at each release (class literal / {@code this}) rather than kept
   * in a local, so a body that already uses that slot is not clobbered.
   */
  private static final class SynchronizedMethodVisitor extends MethodVisitor {
    private final Plan plan;
    private final boolean isStatic;
    private final String ownerInternalName;
    private final String currentDescriptor;
    private final Label tryStart = new Label();
    private final Label tryEnd = new Label();
    private final Label handler = new Label();
    private final Label normalExit = new Label();
    /** First slot past `this`/parameters. */
    private int base = -1;
    /** The parked return value (all returns of one method share the method's return type). */
    private int valueSlot = -1;
    private int throwableSlot = -1;
    private int returnOpcode = -1;

    SynchronizedMethodVisitor(
        MethodVisitor next, Plan plan, boolean isStatic, String ownerInternalName,
        String descriptor) {
      super(Opcodes.ASM9, next);
      this.plan = plan;
      this.isStatic = isStatic;
      this.ownerInternalName = ownerInternalName;
      this.currentDescriptor = descriptor;
    }

    private int freeSlot() {
      if (base < 0) {
        base = isStatic ? 0 : 1;
        for (org.objectweb.asm.Type argument :
            org.objectweb.asm.Type.getArgumentTypes(currentDescriptor)) {
          base += argument.getSize();
        }
      }
      int slot = base;
      base++;
      return slot;
    }

    /** Pushes the monitor object: the class literal for a static method, {@code this} otherwise. */
    private void pushMonitor() {
      if (isStatic) {
        super.visitLdcInsn(org.objectweb.asm.Type.getObjectType(ownerInternalName));
      } else {
        super.visitVarInsn(Opcodes.ALOAD, 0);
      }
    }

    @Override
    public void visitCode() {
      super.visitCode();
      // hookEnter(monitor); monitorenter(monitor).
      pushMonitor();
      super.visitMethodInsn(
          Opcodes.INVOKESTATIC, plan.hookOwner, plan.beforeEnter,
          "(Ljava/lang/Object;)V", false);
      pushMonitor();
      super.visitInsn(Opcodes.MONITORENTER);
      super.visitLabel(tryStart);
    }

    @Override
    public void visitInsn(int opcode) {
      if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) {
        // Every return jumps to one shared tail placed outside the try range (a release inside the
        // range would let the handler release the monitor a second time). The value is parked in
        // a local; all returns of this method share its type.
        returnOpcode = opcode;
        if (opcode != Opcodes.RETURN) {
          if (valueSlot < 0) {
            valueSlot = freeSlot();
          }
          super.visitVarInsn(storeOpcode(opcode), valueSlot);
        }
        super.visitJumpInsn(Opcodes.GOTO, normalExit);
        return;
      }
      super.visitInsn(opcode);
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
      super.visitLabel(tryEnd);
      // The try range covers the body and the GOTO jumps (GOTO cannot throw, so including it is
      // harmless); it excludes the release below.
      super.visitTryCatchBlock(tryStart, tryEnd, handler, "java/lang/Throwable");

      // Exceptional exit: release, observe, re-throw. Not inside the try range, so a throw here
      // cannot double-release.
      super.visitLabel(handler);
      throwableSlot = freeSlot();
      super.visitVarInsn(Opcodes.ASTORE, throwableSlot);
      pushMonitor();
      super.visitInsn(Opcodes.MONITOREXIT);
      super.visitMethodInsn(
          Opcodes.INVOKESTATIC, plan.hookOwner, plan.afterExit, "()V", false);
      super.visitVarInsn(Opcodes.ALOAD, throwableSlot);
      super.visitInsn(Opcodes.ATHROW);

      // Normal exit: release, observe, then return the parked value. The release precedes the
      // observer so a hook that calls an application method cannot deadlock on this same lock.
      // A method with no return instruction (an infinite loop, or a body that always throws) did
      // not jump here, so its tail is dead code assigned no frame; emit it only when a return
      // actually occurred, and never emit the label otherwise.
      if (returnOpcode >= 0) {
        super.visitLabel(normalExit);
        pushMonitor();
        super.visitInsn(Opcodes.MONITOREXIT);
        super.visitMethodInsn(
            Opcodes.INVOKESTATIC, plan.hookOwner, plan.afterExit, "()V", false);
        if (returnOpcode != Opcodes.RETURN && valueSlot >= 0) {
          super.visitVarInsn(loadOpcode(returnOpcode), valueSlot);
        }
        super.visitInsn(returnOpcode);
      }
      super.visitMaxs(maxStack, Math.max(maxLocals, base < 0 ? maxLocals : base));
    }
  }


  private static int storeOpcode(int returnOpcode) {
    switch (returnOpcode) {
      case Opcodes.IRETURN:
        return Opcodes.ISTORE;
      case Opcodes.LRETURN:
        return Opcodes.LSTORE;
      case Opcodes.FRETURN:
        return Opcodes.FSTORE;
      case Opcodes.DRETURN:
        return Opcodes.DSTORE;
      default:
        return Opcodes.ASTORE;
    }
  }

  private static int loadOpcode(int returnOpcode) {
    switch (returnOpcode) {
      case Opcodes.IRETURN:
        return Opcodes.ILOAD;
      case Opcodes.LRETURN:
        return Opcodes.LLOAD;
      case Opcodes.FRETURN:
        return Opcodes.FLOAD;
      case Opcodes.DRETURN:
        return Opcodes.DLOAD;
      default:
        return Opcodes.ALOAD;
    }
  }
}
