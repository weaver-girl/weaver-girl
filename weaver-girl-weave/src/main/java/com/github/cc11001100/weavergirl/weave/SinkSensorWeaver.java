package com.github.cc11001100.weavergirl.weave;

import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Weaves a taint sink check into a method's own body: the arguments on entry, or the returned
 * value before it leaves.
 *
 * <p>Why this exists: an IAST sink often lives <em>inside</em> a method whose arguments the
 * caller passes and which never returns to a caller-side hook — a response writer that flushes,
 * a template that evaluates, a URL that connects on entry. A method interceptor can run
 * <em>around</em> these, but its protocol costs an enter/exit pair and cannot hand the value to the
 * base's taint engine before the body runs. The instruction-level pass can: it emits one
 * {@code Taint.sink(kind, args...)} call, which the engine's own runtime treats exactly like every
 * other sink finding.
 *
 * <p>This replaces a product's hand-written {@code ClassFileTransformer}: the same value check, but
 * governed by the base's lifecycle, class filters and isolation, and it never targets a product
 * class (a woven call must resolve from the application loader, and {@code Taint} is the only
 * thing that does).
 *
 * <p>The check is branchless and returns {@code boolean}, which is discarded: the method's own
 * control flow and stack map are unchanged, so a retransform is safe. It is idempotent — a method
 * that already carries a sink call from this weaver is left alone.
 *
 * <p>{@code <clinit>} is skipped: a static initializer runs during class linkage, where a sink
 * callback should not run before an application can consume a finding.
 *
 * @since 1.0.0
 */
public final class SinkSensorWeaver {

  /** The sink runtime every woven call targets. */
  static final String TAINT_OWNER = "com/github/cc11001100/weavergirl/api/taint/Taint";

  /** The bootstrap bridge: the refused block reads the rejection style and throws its exception. */
  static final String BRIDGE_OWNER = "com/github/cc11001100/weavergirl/api/taint/TaintBridge";

  /** The exception a loud rejection throws. */
  static final String BLOCKED_EXCEPTION =
      "com/github/cc11001100/weavergirl/api/taint/TaintBlockedException";

  /** {@code public static boolean sink(String, Object...)}. */
  static final String SINK_DESCRIPTOR = "(Ljava/lang/String;[Ljava/lang/Object;)Z";

  /**
   * One check to weave into a method.
   *
   * @param ownerType the class that declares the method
   * @param methodName the method name
   * @param methodDescriptor the method's JVM descriptor, or null for any overload
   * @param sinkKind the sink label recorded in the finding
   * @param argumentIndexes the zero-based parameter positions to check on entry, or empty for none
   * @param returnValue whether to check the returned value before the method returns
   * @param blockOnHit whether a hit refuses to run the method body (RASP)
   */
  public static final class Plan {
    private final String ownerInternalName;
    private final String methodName;
    private final String methodDescriptor;
    private final String sinkKind;
    private final int[] argumentIndexes;
    private final boolean returnValue;
    private final boolean receiver;
    private final boolean blockOnHit;

    /**
     * Creates a plan.
     *
     * @param ownerInternalName the declaring class's internal name
     * @param methodName the method name
     * @param methodDescriptor the descriptor, or null for any
     * @param sinkKind the sink label
     * @param argumentIndexes the parameters to check on entry, or null for none
     * @param returnValue true to also check the returned value
     */
    public Plan(
        String ownerInternalName,
        String methodName,
        String methodDescriptor,
        String sinkKind,
        int[] argumentIndexes,
        boolean returnValue) {
      this(
          ownerInternalName,
          methodName,
          methodDescriptor,
          sinkKind,
          argumentIndexes,
          returnValue,
          false,
          false);
    }

    /**
     * Creates a plan, optionally checking the receiver on entry.
     *
     * @param ownerInternalName the declaring class's internal name
     * @param methodName the method name
     * @param methodDescriptor the descriptor, or null for any
     * @param sinkKind the sink label
     * @param argumentIndexes the parameters to check on entry, or null for none
     * @param returnValue true to also check the returned value
     * @param receiver true to also check {@code this} on entry (skipped for a static method)
     * @param blockOnHit true to refuse the method body when the check hits (RASP)
     */
    public Plan(
        String ownerInternalName,
        String methodName,
        String methodDescriptor,
        String sinkKind,
        int[] argumentIndexes,
        boolean returnValue,
        boolean receiver) {
      this(
          ownerInternalName,
          methodName,
          methodDescriptor,
          sinkKind,
          argumentIndexes,
          returnValue,
          receiver,
          false);
    }

    /**
     * Creates a plan, optionally refusing the method body when a check hits.
     *
     * <p>This is the RASP half: a sink that is tainted is not just reported, the call does not run.
     * The refusal happens <em>after</em> the finding is emitted, so a blocked call is still
     * recorded. A {@code void} method returns without doing anything; any other method answers its
     * type's zero value, which is what a caller sees for a refused call.
     *
     * @param ownerInternalName the declaring class's internal name
     * @param methodName the method name
     * @param methodDescriptor the descriptor, or null for any
     * @param sinkKind the sink label
     * @param argumentIndexes the parameters to check on entry, or null for none
     * @param returnValue true to also check the returned value
     * @param receiver true to also check {@code this} on entry
     * @param blockOnHit true to refuse the method body when the check hits
     * @since 1.0.0
     */
    public Plan(
        String ownerInternalName,
        String methodName,
        String methodDescriptor,
        String sinkKind,
        int[] argumentIndexes,
        boolean returnValue,
        boolean receiver,
        boolean blockOnHit) {
      this.ownerInternalName = ownerInternalName;
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.sinkKind = sinkKind;
      this.argumentIndexes = argumentIndexes == null ? new int[0] : argumentIndexes.clone();
      this.returnValue = returnValue;
      this.receiver = receiver;
      this.blockOnHit = blockOnHit;
    }

    /**
     * The internal name of the declaring class.
     *
     * @return the owner's internal name
     */
    public String ownerInternalName() {
      return ownerInternalName;
    }

    boolean selects(String name, String descriptor) {
      if (!methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  private SinkSensorWeaver() {}

  /**
   * Instruments the planned methods.
   *
   * @param classFile the original bytes
   * @param plans the checks to weave; plans for a different class are ignored
   * @return the rewritten bytes; unchanged when nothing matched
   */
  public static byte[] weave(byte[] classFile, List<Plan> plans) {
    if (plans == null || plans.isEmpty()) {
      return classFile;
    }
    ClassReader reader = new ClassReader(classFile);
    final String className = reader.getClassName();
    // Keep only the plans for this class; an unrelated plan must not make the weaver claim a class.
    final List<Plan> applicable = new ArrayList<>(plans.size());
    for (int i = 0; i < plans.size(); i++) {
      if (plans.get(i).ownerInternalName().equals(className)) {
        applicable.add(plans.get(i));
      }
    }
    if (applicable.isEmpty()) {
      return classFile;
    }
    // Pre-read each method's local count so a parked return value starts past every body local.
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
    Adapter adapter = new Adapter(writer, applicable, maxLocals);
    reader.accept(adapter, ClassReader.EXPAND_FRAMES);
    return adapter.wovenAnything ? writer.toByteArray() : classFile;
  }

  /** Weaves the sink check into each selected method of the one class. */
  private static final class Adapter extends ClassVisitor {
    private final List<Plan> plans;
    private final java.util.Map<String, Integer> maxLocals;
    boolean wovenAnything;

    Adapter(ClassVisitor next, List<Plan> plans, java.util.Map<String, Integer> maxLocals) {
      super(Opcodes.ASM9, next);
      this.plans = plans;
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
      final List<Plan> selected = new ArrayList<>(plans.size());
      for (int i = 0; i < plans.size(); i++) {
        if (plans.get(i).selects(name, descriptor)) {
          selected.add(plans.get(i));
        }
      }
      if (selected.isEmpty()) {
        return next;
      }
      wovenAnything = true;
      final int freeSlot =
          maxLocals.containsKey(name + descriptor) ? maxLocals.get(name + descriptor) : -1;
      return new SensorMethodVisitor(next, access, descriptor, selected, freeSlot);
    }
  }

  /** Prepends the entry checks and appends the return-value checks. */
  private static final class SensorMethodVisitor extends MethodVisitor {
    private final int access;
    private final String descriptor;
    private final List<Plan> plans;

    SensorMethodVisitor(
        MethodVisitor next, int access, String descriptor, List<Plan> plans, int freeSlot) {
      super(Opcodes.ASM9, next);
      this.access = access;
      this.descriptor = descriptor;
      this.plans = plans;
      this.freeSlot = freeSlot;
    }

    @Override
    public void visitCode() {
      super.visitCode();
      Type[] parameters = Type.getArgumentTypes(descriptor);
      boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
      for (Plan plan : plans) {
        if (plan.receiver && !isStatic) {
          // The object itself: slot 0 on an instance method. A sink that acts on its own state
          // carries a payload with no argument naming it.
          super.visitLdcInsn(plan.sinkKind);
          super.visitInsn(Opcodes.ICONST_1);
          super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
          super.visitInsn(Opcodes.DUP);
          super.visitInsn(Opcodes.ICONST_0);
          super.visitVarInsn(Opcodes.ALOAD, 0);
          super.visitInsn(Opcodes.AASTORE);
          invokeSink(plan.blockOnHit, plan.sinkKind);
        }
        for (int index : plan.argumentIndexes) {
          if (index < 0 || index >= parameters.length) {
            continue;
          }
          Type parameter = parameters[index];
          if (parameter.getSort() == Type.VOID) {
            continue;
          }
          // The value is boxed when primitive: an Object[] cannot hold an int, and a numeric
          // argument still participates in taint when the engine registered it by value.
          super.visitLdcInsn(plan.sinkKind);
          super.visitInsn(Opcodes.ICONST_1);
          super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
          super.visitInsn(Opcodes.DUP);
          super.visitInsn(Opcodes.ICONST_0);
          super.visitVarInsn(parameter.getOpcode(Opcodes.ILOAD), slotOf(parameters, index, isStatic));
          box(parameter);
          super.visitInsn(Opcodes.AASTORE);
          invokeSink(plan.blockOnHit, plan.sinkKind);
        }
      }
    }

    @Override
    public void visitInsn(int opcode) {
      Type returnType = Type.getReturnType(descriptor);
      if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.ARETURN) {
        // [value] -> park -> [sink args] -> check -> reload. No DUP: a category-2 value (long,
        // double) cannot be duplicated, and a plain store/reload works for every category.
        final int slot = freeSlot;
        for (Plan plan : plans) {
          if (!plan.returnValue || slot < 0) {
            continue;
          }
          super.visitVarInsn(returnType.getOpcode(Opcodes.ISTORE), slot);
          super.visitLdcInsn(plan.sinkKind);
          super.visitInsn(Opcodes.ICONST_1);
          super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
          super.visitInsn(Opcodes.DUP);
          super.visitInsn(Opcodes.ICONST_0);
          super.visitVarInsn(returnType.getOpcode(Opcodes.ILOAD), slot);
          box(returnType);
          super.visitInsn(Opcodes.AASTORE);
          invokeSink(plan.blockOnHit, plan.sinkKind);
          super.visitVarInsn(returnType.getOpcode(Opcodes.ILOAD), slot);
        }
      }
      super.visitInsn(opcode);
    }

    /** First slot past every body local; {@code -1} when the pre-read could not determine it. */
    private final int freeSlot;

    /** The refusal label, created on first blocked check; null until one is emitted. */
    private Label refuseLabel;

    /** The sink kind reported with a loud rejection; the first blocking site sets it. */
    private String refusalSinkKind;



    /**
     * Calls the sink check. With {@code block} true a hit jumps to the refusal label instead of
     * being discarded; the label's body is emitted in {@code visitMaxs}.
     */
    private void invokeSink(boolean block, String sinkKind) {
      super.visitMethodInsn(Opcodes.INVOKESTATIC, TAINT_OWNER, "sink", SINK_DESCRIPTOR, false);
      if (!block) {
        super.visitInsn(Opcodes.POP);
        return;
      }
      if (refuseLabel == null) {
        refuseLabel = new Label();
        refusalSinkKind = sinkKind;
      }
      super.visitJumpInsn(Opcodes.IFNE, refuseLabel);
    }

    /** Emits the refusal: return the method's type's zero value (void means just return). */
    private void emitRefusal() {
      // The policy may want a loud failure (a request that would "succeed" with empty data is
      // usually worse than one that errors). The switch lives on the bootstrap bridge, so a JDK
      // class carrying this check resolves it.
      Label quiet = new Label();
      super.visitMethodInsn(
          Opcodes.INVOKESTATIC, BRIDGE_OWNER, "blockThrows", "()Z", false);
      super.visitJumpInsn(Opcodes.IFEQ, quiet);
      super.visitTypeInsn(Opcodes.NEW, BLOCKED_EXCEPTION);
      super.visitInsn(Opcodes.DUP);
      super.visitLdcInsn(refusalSinkKind);
      super.visitMethodInsn(
          Opcodes.INVOKESPECIAL,
          BLOCKED_EXCEPTION,
          "<init>",
          "(Ljava/lang/String;)V",
          false);
      super.visitInsn(Opcodes.ATHROW);
      super.visitLabel(quiet);
      Type returnType = Type.getReturnType(descriptor);
      switch (returnType.getSort()) {
        case Type.VOID:
          super.visitInsn(Opcodes.RETURN);
          return;
        case Type.BOOLEAN:
        case Type.BYTE:
        case Type.CHAR:
        case Type.SHORT:
        case Type.INT:
          super.visitInsn(Opcodes.ICONST_0);
          super.visitInsn(Opcodes.IRETURN);
          return;
        case Type.LONG:
          super.visitInsn(Opcodes.LCONST_0);
          super.visitInsn(Opcodes.LRETURN);
          return;
        case Type.FLOAT:
          super.visitInsn(Opcodes.FCONST_0);
          super.visitInsn(Opcodes.FRETURN);
          return;
        case Type.DOUBLE:
          super.visitInsn(Opcodes.DCONST_0);
          super.visitInsn(Opcodes.DRETURN);
          return;
        default:
          super.visitInsn(Opcodes.ACONST_NULL);
          super.visitInsn(Opcodes.ARETURN);
      }
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocalsCount) {
      if (refuseLabel != null) {
        super.visitLabel(refuseLabel);
        emitRefusal();
      }
      super.visitMaxs(maxStack, maxLocalsCount);
    }

    /** Boxes a value for the {@code Object[]}; a reference is already an Object. */
    private void box(Type type) {
      String owner;
      String boxDescriptor;
      switch (type.getSort()) {
        case Type.BOOLEAN:
          owner = "java/lang/Boolean";
          boxDescriptor = "(Z)Ljava/lang/Boolean;";
          break;
        case Type.CHAR:
          owner = "java/lang/Character";
          boxDescriptor = "(C)Ljava/lang/Character;";
          break;
        case Type.BYTE:
          owner = "java/lang/Byte";
          boxDescriptor = "(B)Ljava/lang/Byte;";
          break;
        case Type.SHORT:
          owner = "java/lang/Short";
          boxDescriptor = "(S)Ljava/lang/Short;";
          break;
        case Type.INT:
          owner = "java/lang/Integer";
          boxDescriptor = "(I)Ljava/lang/Integer;";
          break;
        case Type.FLOAT:
          owner = "java/lang/Float";
          boxDescriptor = "(F)Ljava/lang/Float;";
          break;
        case Type.LONG:
          owner = "java/lang/Long";
          boxDescriptor = "(J)Ljava/lang/Long;";
          break;
        case Type.DOUBLE:
          owner = "java/lang/Double";
          boxDescriptor = "(D)Ljava/lang/Double;";
          break;
        default:
          return;
      }
      super.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "valueOf", boxDescriptor, false);
    }
  }

  /** The local-variable slot of a parameter, accounting for {@code this} on an instance method. */
  private static int slotOf(Type[] parameters, int index, boolean isStatic) {
    int slot = isStatic ? 0 : 1;
    for (int i = 0; i < index; i++) {
      slot += parameters[i].getSize();
    }
    return slot;
  }
}
