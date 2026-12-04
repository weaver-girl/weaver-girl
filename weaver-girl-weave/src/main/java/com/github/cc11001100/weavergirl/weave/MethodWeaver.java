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
 * The self-designed method weaver: rewrites a class file so that every selected method calls a
 * static hook on entry, on every normal return, and when it throws.
 *
 * <p>This is the engine the hook base runs on. It is written directly against ASM so the framework
 * owns every instruction it emits — how many bytes an advice adds, which calls are on the hot path,
 * and how the try/catch is laid out. Delegating that to another library means inheriting its
 * inlining decisions, its advice size, and any limit it imposes on what can be woven; the earlier
 * Byte Buddy-based path could not keep the inlined body small enough for HotSpot to keep optimising
 * the target method, and that ceiling could not be moved from outside.
 *
 * <p>The emitted shape mirrors what an advice-inlining weaver produces:
 *
 * <pre>
 *   try {
 *     hookEnter();          // first instruction of the original body
 *     original body         // every RETURN rewritten to: hookExit(); return
 *   } catch (Throwable t) {
 *     hookThrowable(t);     // then rethrow the same Throwable
 *   }
 * </pre>
 *
 * <p>Three details matter for correctness and are easy to get wrong:
 *
 * <ul>
 *   <li>A return value is already on the stack when RETURN is reached, so it is stored in a fresh
 *       local before the no-argument exit call and reloaded after. Calling the hook with the value
 *       still on the stack fails verification with an operand-stack underflow.
 *   <li>The catch handler arrives with the Throwable on the stack. It is stored, reloaded, passed
 *       to the hook, then reloaded again for ATHROW — a hook that consumed the value would leave
 *       ATHROW with nothing to pop.
 *   <li>The try-catch range is registered before the handler label is emitted.
 * </ul>
 *
 * <p>Frame computation tells ASM never to load the classes being rewritten: a weaving agent runs
 * inside a class loader that must not resolve the target's supertypes.
 *
 * @since 1.0.0
 */
public final class MethodWeaver {

  /**
   * One method to weave and the static hook methods to call.
   *
   * @param methodName the method to weave, or null for every method
   * @param methodDescriptor the exact descriptor to weave, or null for any
   * @param hookOwner the internal name ({@code java/lang/Foo}) of the class holding the hooks
   * @param enterDescriptor the descriptor of the entry hook, a no-argument void method
   * @param exitDescriptor the descriptor of the exit hook, a no-argument void method
   * @param throwableDescriptor the descriptor of the throwable hook, taking one Throwable
   */
  /**
   * Which parts of the enter/exit/throwable protocol to emit.
   *
   * <p>Constructors and class initializers cannot be wrapped in a try/catch: a {@code <init>} may
   * not put its {@code super()} call inside one, and a {@code <clinit>} is neither skippable nor
   * resumable, so an exception in a static initializer cannot be intercepted and rethrown the way
   * a normal method's can. Those two shapes therefore weave with {@link #NO_THROWABLE}. Expressing
   * the choice as a mode keeps the weaving rules in one place instead of in five advice classes.
   */
  public enum Mode {
    /** enter, exit on every return, and a try/catch calling the throwable hook. */
    STANDARD,
    /** enter and exit on every return, no try/catch (constructors and class initializers). */
    NO_THROWABLE,
    /** enter only (a hook that observes the call before it runs). */
    ENTER_ONLY,
    /** exit only (a hook that observes a return or a thrown exception). */
    EXIT_ONLY,
    /**
     * A hook that may replace the arguments: it receives a boxed {@code Object[]} of every
     * argument, and whatever it leaves in that array is written back into the parameter slots
     * before the body runs.
     *
     * <p>Boxing every argument is only acceptable because this mode is used for the rare hook that
     * actually rewrites input — task submission, not a per-request call. A method whose arguments
     * cannot be boxed (a primitive wider than a slot, a value type) is still handled: the boxed
     * array is the hook's view, and the write-back only touches slots whose argument was present.
     */
    REWRITE_ARGUMENTS,
    /**
     * Instrument the exceptional exit: the handler asks the hook what to do and can swallow the
     * exception (returning the method's default value) instead of rethrowing it.
     *
     * <p>The hook decides by returning a replacement to throw, or {@code null} to swallow. A
     * swallowed exception has to leave a value on the stack for the return instruction the handler
     * jumps to, which is why the engine emits a per-return-type "return the default" tail rather
     * than a bare {@code return}.
     */
    CATCH,
    /**
     * A field accessor: the enter hook may replace the argument (a write), and the exit hook may
     * replace the returned value (a read). Emitted as argument rewrite plus exit replacement.
     *
     * <p>This is a composition rather than a new protocol: a getter takes no arguments and its
     * read is the return, a setter takes the value as its argument and returns nothing. Both are
     * expressed by the same two hooks, so one mode covers the accessor pair.
     */
    FIELD_ACCESSOR
  }

  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final Mode mode;

    Plan(String methodName, String methodDescriptor, String hookOwner, Mode mode) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.mode = mode;
    }

    /**
     * Plan that weaves every method called {@code name} and calls the three conventional hooks.
     *
     * @param name the method name to weave
     * @param hookOwner the internal name of the class holding {@code hookEnter}/{@code hookExit}/
     *     {@code hookThrowable}
     * @return a plan for that method
     */
    public static Plan forMethod(String name, String hookOwner) {
      return new Plan(name, null, hookOwner, Mode.STANDARD);
    }

    /**
     * Plan with an explicit weaving mode.
     *
     * @param name the method name to weave
     * @param hookOwner the internal name of the hook holder
     * @param mode which protocol parts to emit
     * @return a plan for that method
     */
    public static Plan forMethod(String name, String hookOwner, Mode mode) {
      return new Plan(name, null, hookOwner, mode);
    }

    /** A plan that selects constructors: no try/catch, because {@code super()} cannot be inside one. */
    public static Plan forConstructors(String hookOwner) {
      return new Plan("<init>", null, hookOwner, Mode.NO_THROWABLE);
    }

    /** A plan that selects the class initializer: no try/catch, and it cannot be skipped. */
    public static Plan forStaticInitializer(String hookOwner) {
      return new Plan("<clinit>", null, hookOwner, Mode.NO_THROWABLE);
    }

    /**
     * A plan whose hook may replace the arguments, run before the body.
     *
     * @param name the method name to weave
     * @param hookOwner the internal name of the hook holder
     * @return a plan that calls {@code hookEnter(Object[])} and writes the array back
     */
    public static Plan forArgumentRewrite(String name, String hookOwner) {
      return new Plan(name, null, hookOwner, Mode.REWRITE_ARGUMENTS);
    }

    /**
     * A plan that lets the hook decide the exceptional exit.
     *
     * <p>The hook receives the thrown exception and returns {@code null} to swallow it (the method
     * returns its default value) or a Throwable to throw instead.
     *
     * @param name the method name to weave
     * @param hookOwner the internal name of the hook holder
     * @return a plan with the catch protocol
     */
    public static Plan forCatch(String name, String hookOwner) {
      return new Plan(name, null, hookOwner, Mode.CATCH);
    }

    /**
     * A plan for a field accessor: the enter hook may replace the written value, the exit hook may
     * replace the read value.
     *
     * @param name the accessor method name ({@code getX}/{@code setX})
     * @param hookOwner the internal name of the hook holder
     * @return a plan with the accessor protocol
     */
    public static Plan forFieldAccessor(String name, String hookOwner) {
      return new Plan(name, null, hookOwner, Mode.FIELD_ACCESSOR);
    }

    public String hookOwner() {
      return hookOwner;
    }

    public String methodName() {
      return methodName;
    }

    public String methodDescriptor() {
      return methodDescriptor;
    }

    public Mode mode() {
      return mode;
    }

    /** Whether this plan selects the named method with the given descriptor. */
    public boolean matches(String name, String descriptor) {
      if (methodName != null && !methodName.equals(name)) {
        return false;
      }
      return methodDescriptor == null || methodDescriptor.equals(descriptor);
    }
  }

  /** The names and descriptors the hooks are looked up by. */
  public static final String ENTER = "hookEnter";

  /** @see #ENTER */
  public static final String EXIT = "hookExit";

  /** @see #ENTER */
  public static final String THROWABLE = "hookThrowable";

  private MethodWeaver() {}

  /**
   * Rewrites {@code classFile}.
   *
   * @param classFile the original class bytes
   * @param plans the methods to weave; a method matching no plan is left untouched
   * @return the rewritten bytes; the original bytes when no plan matched
   */
  public static byte[] weave(byte[] classFile, List<Plan> plans) {
    if (plans == null || plans.isEmpty()) {
      return classFile;
    }
    ClassReader reader = new ClassReader(classFile);
    ClassWriter writer =
        new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES) {
          @Override
          protected String getCommonSuperClass(String a, String b) {
            // A weaving agent cannot load the classes it rewrites, and resolving a supertype may
            // initialize it. Answering Object is always a valid (if coarse) frame and never fails.
            return "java/lang/Object";
          }
        };
    Weaver adapter = new Weaver(writer, plans);
    reader.accept(adapter, ClassReader.EXPAND_FRAMES);
    return adapter.wovenAnything ? writer.toByteArray() : classFile;
  }

  /**
   * Routes each method to a weaving visitor when a plan selects it.
   *
   * <p>Plans are indexed by method name once, not scanned per method: a bulk install registers
   * thousands of plans, most of which are for other classes, and comparing every method against
   * every plan made the cost of weaving a class grow with the size of the whole registry.
   */
  private static final class Weaver extends ClassVisitor {
    private final java.util.Map<String, List<Plan>> byName;
    private final List<Plan> wildcard;
    boolean wovenAnything;

    Weaver(ClassVisitor next, List<Plan> plans) {
      super(Opcodes.ASM9, next);
      java.util.Map<String, List<Plan>> indexed = new java.util.HashMap<>(plans.size() * 2);
      List<Plan> anyName = new ArrayList<>(1);
      for (Plan plan : plans) {
        String name = plan.methodName;
        if (name == null) {
          anyName.add(plan);
        } else {
          List<Plan> bucket = indexed.get(name);
          if (bucket == null) {
            bucket = new ArrayList<>(1);
            indexed.put(name, bucket);
          }
          bucket.add(plan);
        }
      }
      this.byName = indexed;
      this.wildcard = anyName;
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor next = super.visitMethod(access, name, descriptor, signature, exceptions);
      if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
        // No body to weave. Constructors and static initializers are handled by the caller's choice
        // of plans, not here: their shapes differ enough that one generic body rewrite is wrong.
        return next;
      }
      List<Plan> candidates = byName.get(name);
      if (candidates == null && wildcard.isEmpty()) {
        return next;
      }
      List<Plan> matching = new ArrayList<>(1);
      for (Plan plan : wildcard) {
        if (plan.methodDescriptor == null || plan.methodDescriptor.equals(descriptor)) {
          matching.add(plan);
        }
      }
      if (candidates != null) {
        for (Plan plan : candidates) {
          if (plan.methodDescriptor == null || plan.methodDescriptor.equals(descriptor)) {
            matching.add(plan);
          }
        }
      }
      if (matching.isEmpty()) {
        return next;
      }
      wovenAnything = true;
      // A method selected by more than one plan is still woven once: the first plan decides which
      // hooks run, because weaving the same body twice would call the hooks twice per invocation.
      return new WeavingMethodVisitor(next, matching.get(0), access, descriptor);
    }
  }

  /** Builds the emitting visitor for one plan; kept public so the embedding wrapper can reuse it. */
  public static final class MethodVisitorFactory {
    private final Plan plan;
    private final int access;
    private final String descriptor;

    MethodVisitorFactory(Plan plan, int access, String descriptor) {
      this.plan = plan;
      this.access = access;
      this.descriptor = descriptor;
    }

    /**
     * Wraps {@code next} with the enter/exit/throwable instrumentation.
     *
     * @param next the visitor the rewritten method must be written to
     * @return the instrumenting visitor
     */
    public MethodVisitor create(MethodVisitor next) {
      return new WeavingMethodVisitor(next, plan, access, descriptor);
    }
  }

  /** Emits the enter / exit / throwable calls around one method body. */
  private static final class WeavingMethodVisitor extends MethodVisitor {
    private final Plan plan;
    private final Label tryStart = new Label();
    private final Label tryEnd = new Label();
    private final Label handler = new Label();
    /** Where CATCH mode jumps to return the method's default value after swallowing an exception. */
    private final Label swallowReturn = new Label();
    /** Local holding the caught Throwable, past every parameter. */
    private final int throwableSlot;
    /** First free local for the return-value temporaries. */
    private final int returnSlotBase;
    private final int access;
    private final String descriptor;
    private boolean entered;
    private int returnSlotCount;

    WeavingMethodVisitor(MethodVisitor next, Plan plan, int access, String descriptor) {
      super(Opcodes.ASM9, next);
      this.plan = plan;
      this.access = access;
      this.descriptor = descriptor;
      // Slots must be reserved from the signature alone: the first instruction can arrive before
      // visitCode on some class-file producers, and an unassigned local would collide with a
      // parameter and fail verification.
      int slots = ((access & Opcodes.ACC_STATIC) != 0) ? 0 : 1;
      for (Type argument : Type.getArgumentTypes(descriptor)) {
        slots += argument.getSize();
      }
      this.throwableSlot = slots;
      // The argument-rewrite mode needs a local for its boxed array before any return temporary.
      this.argumentArraySlot = slots + 1;
      this.returnSlotBase = slots + 2;
    }

    /** Local holding the hook's {@code Object[]} of arguments in REWRITE_ARGUMENTS mode. */
    private int argumentArraySlot;

    /**
     * Emits the argument-rewrite sequence: box every argument into a fresh {@code Object[]}, call
     * the hook with it, then read each element back out and store it into the parameter slot.
     *
     * <p>The boxing is per invocation, which is why this mode is only selected for hooks that
     * rewrite input — the caller has already decided the call is rare enough to afford it.
     */
    private void emitArgumentRewrite() {
      if (plan.mode() != Mode.REWRITE_ARGUMENTS && plan.mode() != Mode.FIELD_ACCESSOR) {
        return;
      }
      Type[] argumentTypes = Type.getArgumentTypes(descriptor);
      int count = argumentTypes.length;
      // Object[] arguments = new Object[count];
      super.visitIntInsn(Opcodes.BIPUSH, count);
      super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
      super.visitVarInsn(Opcodes.ASTORE, argumentArraySlot);
      int localSlot = ((access & Opcodes.ACC_STATIC) != 0) ? 0 : 1;
      for (int i = 0; i < count; i++) {
        Type argumentType = argumentTypes[i];
        super.visitVarInsn(Opcodes.ALOAD, argumentArraySlot);
        super.visitIntInsn(Opcodes.BIPUSH, i);
        super.visitVarInsn(argumentType.getOpcode(Opcodes.ILOAD), localSlot);
        box(argumentType);
        super.visitInsn(Opcodes.AASTORE);
        localSlot += argumentType.getSize();
      }
      // hookEnter(arguments);
      super.visitVarInsn(Opcodes.ALOAD, argumentArraySlot);
      super.visitMethodInsn(
          Opcodes.INVOKESTATIC, plan.hookOwner(), ENTER,
          "([Ljava/lang/Object;)V", false);
      // Write the array back into the parameter slots, unboxing each element.
      localSlot = ((access & Opcodes.ACC_STATIC) != 0) ? 0 : 1;
      for (int i = 0; i < count; i++) {
        Type argumentType = argumentTypes[i];
        super.visitVarInsn(Opcodes.ALOAD, argumentArraySlot);
        super.visitIntInsn(Opcodes.BIPUSH, i);
        super.visitInsn(Opcodes.AALOAD);
        unbox(argumentType);
        super.visitVarInsn(argumentType.getOpcode(Opcodes.ISTORE), localSlot);
        localSlot += argumentType.getSize();
      }
    }

    /** Boxes the value on the stack, leaving a reference. */
    private void box(Type type) {
      switch (type.getSort()) {
        case Type.BOOLEAN:
          super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Boolean", "valueOf",
              "(Z)Ljava/lang/Boolean;", false);
          return;
        case Type.BYTE:
          super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Byte", "valueOf",
              "(B)Ljava/lang/Byte;", false);
          return;
        case Type.CHAR:
          super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Character", "valueOf",
              "(C)Ljava/lang/Character;", false);
          return;
        case Type.SHORT:
          super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Short", "valueOf",
              "(S)Ljava/lang/Short;", false);
          return;
        case Type.INT:
          super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf",
              "(I)Ljava/lang/Integer;", false);
          return;
        case Type.LONG:
          super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf",
              "(J)Ljava/lang/Long;", false);
          return;
        case Type.FLOAT:
          super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Float", "valueOf",
              "(F)Ljava/lang/Float;", false);
          return;
        case Type.DOUBLE:
          super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Double", "valueOf",
              "(D)Ljava/lang/Double;", false);
          return;
        default:
          // A reference is already boxed.
          return;
      }
    }

    /** Unboxes the reference on the stack into the primitive {@code type}, or casts it through. */
    private void unbox(Type type) {
      switch (type.getSort()) {
        case Type.BOOLEAN:
          super.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Boolean");
          super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false);
          return;
        case Type.BYTE:
          super.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Byte");
          super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Byte", "byteValue", "()B", false);
          return;
        case Type.CHAR:
          super.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Character");
          super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Character", "charValue", "()C", false);
          return;
        case Type.SHORT:
          super.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Short");
          super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Short", "shortValue", "()S", false);
          return;
        case Type.INT:
          super.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Integer");
          super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false);
          return;
        case Type.LONG:
          super.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Long");
          super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Long", "longValue", "()J", false);
          return;
        case Type.FLOAT:
          super.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Float");
          super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Float", "floatValue", "()F", false);
          return;
        case Type.DOUBLE:
          super.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Double");
          super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Double", "doubleValue", "()D", false);
          return;
        default:
          super.visitTypeInsn(Opcodes.CHECKCAST, type.getInternalName());
          return;
      }
    }

    @Override
    public void visitCode() {
      // The enter hook goes at visitCode, which is the one point guaranteed to precede the whole
      // body. Inserting it lazily at the first instruction is wrong: the first instruction may
      // already be inside a branch (an `if` whose condition was consumed), and the hook would end
      // up only on one path — measured as one enter for a method called twice.
      super.visitCode();
      if (plan.mode() == Mode.REWRITE_ARGUMENTS || plan.mode() == Mode.FIELD_ACCESSOR) {
        emitArgumentRewrite();
        return;
      }
      if (plan.mode() == Mode.CATCH) {
        // The catch protocol only observes the exceptional exit; the enter call would be an extra
        // hook the caller never asked for. The try range still needs its start label.
        entered = true;
        super.visitLabel(tryStart);
        return;
      }
      if (plan.mode() != Mode.EXIT_ONLY) {
        enterOnce();
      }
    }

    private void enterOnce() {
      if (entered) {
        return;
      }
      entered = true;
      if (plan.mode() != Mode.EXIT_ONLY && plan.mode() != Mode.ENTER_ONLY) {
        super.visitLabel(tryStart);
      }
      super.visitMethodInsn(
          Opcodes.INVOKESTATIC, plan.hookOwner(), ENTER, noArgVoid(), false);
    }

    @Override
    public void visitInsn(int opcode) {
      // Some producers emit an instruction before visitCode; the enter hook still has to land
      // before the body, so it is also attempted here (enterOnce is idempotent). REWRITE_ARGUMENTS
      // has already emitted its call at visitCode and must not also emit the no-argument one.
      if (plan.mode() != Mode.EXIT_ONLY
          && plan.mode() != Mode.REWRITE_ARGUMENTS
          && plan.mode() != Mode.CATCH
          && plan.mode() != Mode.FIELD_ACCESSOR) {
        enterOnce();
      }
      if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN
          && plan.mode() == Mode.FIELD_ACCESSOR) {
        // The accessor's read: hand the value to the hook, which may replace it.
        Type returnType = Type.getReturnType(descriptor);
        if (returnType.getSort() != Type.VOID) {
          // The value is on the stack here; box it in place, call the hook, unbox the answer and
          // leave it on the stack where the RETURN expects it.
          box(returnType);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC, plan.hookOwner(), EXIT,
              "(Ljava/lang/Object;)Ljava/lang/Object;", false);
          unbox(returnType);
        }
      }
      if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN
          && (plan.mode() == Mode.STANDARD
              || plan.mode() == Mode.NO_THROWABLE
              || plan.mode() == Mode.EXIT_ONLY)) {
        if (opcode == Opcodes.RETURN) {
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC, plan.hookOwner(), EXIT, noArgVoid(), false);
        } else {
          // The return value is already on the stack; calling the hook would push onto it.
          int slot = returnSlotBase + returnSlotCount++;
          super.visitVarInsn(storeOpcode(opcode), slot);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC, plan.hookOwner(), EXIT, noArgVoid(), false);
          super.visitVarInsn(loadOpcode(opcode), slot);
        }
      }
      super.visitInsn(opcode);
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
      // A constructor's super() call and a class initializer's body cannot live inside a
      // try/catch at the JVM level, so only the modes that ask for a handler get one.
      boolean needsHandler = plan.mode() == Mode.STANDARD || plan.mode() == Mode.CATCH;
      if (entered && needsHandler) {
        // The range has to be registered before the handler label is visited, so the verifier sees
        // the Throwable on the stack where the handler starts.
        super.visitTryCatchBlock(tryStart, tryEnd, handler, "java/lang/Throwable");
        super.visitLabel(tryEnd);
        super.visitLabel(handler);
        super.visitVarInsn(Opcodes.ASTORE, throwableSlot);
        if (plan.mode() == Mode.CATCH) {
          emitCatchHandler();
        } else {
          super.visitVarInsn(Opcodes.ALOAD, throwableSlot);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC, plan.hookOwner(), THROWABLE, thThrowable(), false);
          super.visitVarInsn(Opcodes.ALOAD, throwableSlot);
          super.visitInsn(Opcodes.ATHROW);
        }
        // The swallow path: leave the method's default value and return normally.
        if (plan.mode() == Mode.CATCH) {
          super.visitLabel(swallowReturn);
          pushDefaultReturnValue();
          super.visitInsn(returnOpcodeFor(Type.getReturnType(descriptor)));
        }
      }
      super.visitMaxs(maxStack, maxLocals);
    }

    /**
     * The catch protocol: call the hook with the Throwable; a non-null answer is thrown instead, a
     * null answer jumps to the default-value return.
     */
    private void emitCatchHandler() {
      super.visitVarInsn(Opcodes.ALOAD, throwableSlot);
      super.visitMethodInsn(
          Opcodes.INVOKESTATIC, plan.hookOwner(), THROWABLE,
          "(Ljava/lang/Throwable;)Ljava/lang/Throwable;", false);
      super.visitInsn(Opcodes.DUP);
      Label rethrow = new Label();
      super.visitJumpInsn(Opcodes.IFNONNULL, rethrow);
      super.visitInsn(Opcodes.POP);
      super.visitJumpInsn(Opcodes.GOTO, swallowReturn);
      super.visitLabel(rethrow);
      super.visitInsn(Opcodes.ATHROW);
    }

    /** Pushes the zero/null value a swallowed exception returns for the method's return type. */
    private void pushDefaultReturnValue() {
      Type returnType = Type.getReturnType(descriptor);
      switch (returnType.getSort()) {
        case Type.VOID:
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
        case Type.OBJECT:
        case Type.ARRAY:
          super.visitInsn(Opcodes.ACONST_NULL);
          return;
        default:
          super.visitInsn(Opcodes.ICONST_0);
      }
    }

    private static int returnOpcodeFor(Type returnType) {
      switch (returnType.getSort()) {
        case Type.VOID:
          return Opcodes.RETURN;
        case Type.LONG:
          return Opcodes.LRETURN;
        case Type.FLOAT:
          return Opcodes.FRETURN;
        case Type.DOUBLE:
          return Opcodes.DRETURN;
        case Type.OBJECT:
        case Type.ARRAY:
          return Opcodes.ARETURN;
        default:
          return Opcodes.IRETURN;
      }
    }

    private String noArgVoid() {
      return "()V";
    }

    private String thThrowable() {
      return "(Ljava/lang/Throwable;)V";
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
}
