package com.github.cc11001100.weavergirl.weave;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Rewrites field reads and writes at the instruction level: every {@code getfield}/{@code putfield}
 * (and the static forms) on a selected field is routed through a static hook, the way Byte Buddy's
 * member substitution does.
 *
 * <p>This is distinct from an accessor rewrite. An accessor is an ordinary method, so the method
 * advice can see it; a direct field access inside any method body cannot. Routing the instruction
 * itself is the only way to observe it, and it is what a field-level plugin actually needs.
 *
 * <p>The hook protocol is the engine's existing one, so a field hook and a method hook run through
 * the same dispatch and the same registry:
 *
 * <ul>
 *   <li>a <b>read</b> becomes {@code readHook(target, owner, name, descriptor) -> value}: the
 *       original value is replaced by whatever the hook returns, and the hook answers its own
 *       value to leave it unchanged.
 *   <li>a <b>write</b> becomes {@code writeHook(target, value, owner, name, descriptor) -> value}:
 *       the hook may replace the value that is actually stored, or answer the original to leave
 *       it unchanged.
 * </ul>
 *
 * <p>The field's identity is passed to every hook rather than baked into the plan's call: one
 * woven body can then route several fields of a class, and a hook that dispatches by
 * {@code (owner, name)} (as a field interceptor does) cannot confuse two fields.
 *
 * <p>Static fields pass {@code null} as the target, matching how the method advice reports a
 * static method's receiver.
 *
 * @since 1.0.0
 */
public final class FieldAccessWeaver {

  /** Read hook: (target, owner, name, descriptor) -> boxed value. */
  static final String READ_DESCRIPTOR =
      "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)"
          + "Ljava/lang/Object;";

  /** Write hook: (target, value, owner, name, descriptor) -> boxed value to store. */
  static final String WRITE_DESCRIPTOR =
      "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;"
          + "Ljava/lang/String;)Ljava/lang/Object;";

  /**
   * One field to route, and the hook methods to route it to.
   *
   * @param ownerType the class that declares the field
   * @param fieldName the field's name
   * @param hookOwner the internal name of the class holding the hooks
   * @param readHook the read hook's name
   * @param writeHook the write hook's name
   */
  public static final class Plan {
    private final String ownerInternalName;
    private final String fieldName;
    private final String hookOwner;
    private final String readHook;
    private final String writeHook;

    /**
     * Creates a plan.
     *
     * @param ownerType the class declaring the field
     * @param fieldName the field name
     * @param hookOwner the internal name of the hook holder
     * @param readHook the read hook method name
     * @param writeHook the write hook method name
     */
    public Plan(
        Class<?> ownerType,
        String fieldName,
        String hookOwner,
        String readHook,
        String writeHook) {
      this(Type.getInternalName(ownerType), fieldName, hookOwner, readHook, writeHook);
    }

    /**
     * Creates a plan from the owner's internal name, for a transform path that has no loaded class
     * (a class being defined).
     *
     * @param ownerInternalName the declaring class's internal name
     * @param fieldName the field name
     * @param hookOwner the internal name of the hook holder
     * @param readHook the read hook method name
     * @param writeHook the write hook method name
     */
    public Plan(
        String ownerInternalName,
        String fieldName,
        String hookOwner,
        String readHook,
        String writeHook) {
      this.ownerInternalName = ownerInternalName;
      this.fieldName = fieldName;
      this.hookOwner = hookOwner;
      this.readHook = readHook;
      this.writeHook = writeHook;
    }

    /**
     * The internal name of the class declaring the field.
     *
     * @return the owner's internal name
     */
    public String ownerInternalName() {
      return ownerInternalName;
    }
  }

  private FieldAccessWeaver() {}

  /**
   * Rewrites every selected field access in {@code classFile}.
   *
   * @param classFile the original bytes
   * @param plans the fields to route; an empty list returns the bytes unchanged
   * @return the rewritten bytes
   */
  public static byte[] weave(byte[] classFile, List<Plan> plans) {
    if (plans == null || plans.isEmpty()) {
      return classFile;
    }
    ClassReader reader = new ClassReader(classFile);
    // Pre-read each method's local count: the temp value slot must sit past every slot the body
    // already uses, and that number is only visible before the visitor runs.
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
    // COMPUTE_FRAMES, not COMPUTE_MAXS: a class compiled for Java 7+ carries a StackMapTable,
    // and inserting instructions without regenerating it produces bytes the verifier rejects.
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
    Adapter adapter = new Adapter(writer, plans, maxLocalsByMethod);
    reader.accept(adapter, ClassReader.SKIP_FRAMES);
    return adapter.wovenAnything ? writer.toByteArray() : classFile;
  }

  /** Routes each instruction through the hooks when the plan selects it. */
  private static final class Adapter extends ClassVisitor {
    private final List<Plan> plans;
    private final java.util.Map<String, Integer> maxLocalsByMethod;
    boolean wovenAnything;

    Adapter(ClassVisitor next, List<Plan> plans, java.util.Map<String, Integer> maxLocalsByMethod) {
      super(Opcodes.ASM9, next);
      this.plans = plans;
      this.maxLocalsByMethod = maxLocalsByMethod;
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor next = super.visitMethod(access, name, descriptor, signature, exceptions);
      Integer declared = maxLocalsByMethod.get(name + descriptor);
      // One slot past the body's own locals for the parked value, one more for the receiver.
      final int valueSlot = declared == null ? -1 : declared;
      final int receiverSlot = declared == null ? -1 : declared + 1;
      return new MethodVisitor(Opcodes.ASM9, next) {
        @Override
        public void visitFieldInsn(int opcode, String owner, String fieldName, String fieldDesc) {
          Plan plan = planFor(owner, fieldName);
          if (plan == null) {
            super.visitFieldInsn(opcode, owner, fieldName, fieldDesc);
            return;
          }
          wovenAnything = true;
          Type fieldType = Type.getType(fieldDesc);
          switch (opcode) {
            case Opcodes.GETFIELD:
              // [receiver] -> [receiver, owner, name, descriptor] -> hook -> [boxedValue].
              super.visitVarInsn(Opcodes.ASTORE, receiverSlot);
              super.visitVarInsn(Opcodes.ALOAD, receiverSlot);
              pushFieldIdentity(owner, fieldName, fieldDesc);
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC,
                  plan.hookOwner,
                  plan.readHook,
                  READ_DESCRIPTOR,
                  false);
              unbox(this, fieldType);
              break;
            case Opcodes.PUTFIELD:
              routeWrite(opcode, owner, fieldName, fieldDesc, fieldType, plan, false);
              break;
            case Opcodes.GETSTATIC:
              // [null, owner, name, descriptor] — a static field has no target.
              super.visitInsn(Opcodes.ACONST_NULL);
              pushFieldIdentity(owner, fieldName, fieldDesc);
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC,
                  plan.hookOwner,
                  plan.readHook,
                  READ_DESCRIPTOR,
                  false);
              unbox(this, fieldType);
              break;
            case Opcodes.PUTSTATIC:
              routeWrite(opcode, owner, fieldName, fieldDesc, fieldType, plan, true);
              break;
            default:
              super.visitFieldInsn(opcode, owner, fieldName, fieldDesc);
          }
        }

        /**
         * A write becomes {@code value = hook(target, value); putfield(target, value)}.
         *
         * <p>The store is kept: only the value travelling through it is replaced, so the field
         * really receives what the hook answered.
         */
        private void routeWrite(
            int opcode, String owner, String fieldName, String fieldDesc,
            Type fieldType, Plan plan, boolean isStatic) {
          if (valueSlot < 0) {
            super.visitFieldInsn(opcode, owner, fieldName, fieldDesc);
            return;
          }
          // The stack holds [receiver, value] for an instance write, [value] for a static one.
          // Park both so the hook receives (target, value, owner, name, descriptor).
          super.visitVarInsn(fieldType.getOpcode(Opcodes.ISTORE), valueSlot);
          if (isStatic) {
            super.visitInsn(Opcodes.ACONST_NULL);
          } else {
            super.visitVarInsn(Opcodes.ASTORE, receiverSlot);
            super.visitVarInsn(Opcodes.ALOAD, receiverSlot);
          }
          super.visitVarInsn(fieldType.getOpcode(Opcodes.ILOAD), valueSlot);
          box(this, fieldType);
          pushFieldIdentity(owner, fieldName, fieldDesc);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC, plan.hookOwner, plan.writeHook, WRITE_DESCRIPTOR, false);
          unbox(this, fieldType);
          // The hook answered the value to store. An instance store still needs a receiver under
          // it, so re-push it; a static store takes the value alone (pushing a null here would
          // leave the operand stack one slot deep and fail verification).
          if (!isStatic) {
            super.visitVarInsn(Opcodes.ALOAD, receiverSlot);
            super.visitInsn(Opcodes.SWAP);
          }
          super.visitFieldInsn(opcode, owner, fieldName, fieldDesc);
        }

        /** Pushes [owner, fieldName, descriptor] — the field's identity for the hook. */
        private void pushFieldIdentity(String owner, String fieldName, String fieldDesc) {
          super.visitLdcInsn(owner);
          super.visitLdcInsn(fieldName);
          super.visitLdcInsn(fieldDesc);
        }
      };
    }

    private Plan planFor(String owner, String fieldName) {
      for (int i = 0; i < plans.size(); i++) {
        Plan plan = plans.get(i);
        if (plan.ownerInternalName().equals(owner) && plan.fieldName.equals(fieldName)) {
          return plan;
        }
      }
      return null;
    }
  }

  static void box(MethodVisitor mv, Type type) {
    switch (type.getSort()) {
      case Type.BOOLEAN:
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false);
        return;
      case Type.BYTE:
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Byte", "valueOf", "(B)Ljava/lang/Byte;", false);
        return;
      case Type.CHAR:
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Character", "valueOf", "(C)Ljava/lang/Character;", false);
        return;
      case Type.SHORT:
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Short", "valueOf", "(S)Ljava/lang/Short;", false);
        return;
      case Type.INT:
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
        return;
      case Type.LONG:
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false);
        return;
      case Type.FLOAT:
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false);
        return;
      case Type.DOUBLE:
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
        return;
      default:
        return;
    }
  }

  static void unbox(MethodVisitor mv, Type type) {
    switch (type.getSort()) {
      case Type.BOOLEAN:
        mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Boolean");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false);
        return;
      case Type.BYTE:
        mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Byte");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Byte", "byteValue", "()B", false);
        return;
      case Type.CHAR:
        mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Character");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Character", "charValue", "()C", false);
        return;
      case Type.SHORT:
        mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Short");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Short", "shortValue", "()S", false);
        return;
      case Type.INT:
        mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Integer");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false);
        return;
      case Type.LONG:
        mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Long");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Long", "longValue", "()J", false);
        return;
      case Type.FLOAT:
        mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Float");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Float", "floatValue", "()F", false);
        return;
      case Type.DOUBLE:
        mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Double");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Double", "doubleValue", "()D", false);
        return;
      default:
        mv.visitTypeInsn(Opcodes.CHECKCAST, type.getInternalName());
    }
  }
}
