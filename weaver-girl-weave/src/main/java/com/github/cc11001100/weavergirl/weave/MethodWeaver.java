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
    FIELD_ACCESSOR,
    /**
     * A method whose enter hook returns a value the exit and throwable hooks receive.
     *
     * <p>Most advice carries state from entry to exit — the invocation built on entry, the field
     * being read, the cflow frame pushed. The engine stores that value in a synthetic local and
     * passes it to {@code hookExit(carried)} and, on the exceptional path,
     * {@code hookThrowable(carried, throwable, methodName, descriptor)}.
     */
    CARRY
  }

  public static final class Plan {
    private final String methodName;
    private final String methodDescriptor;
    private final String hookOwner;
    private final Mode mode;
    private final HookNames hookNames;
    /**
     * A second plan to run on the same method after this one, or null.
     *
     * <p>Only the rewrite protocol composes with another: it runs before the body and changes the
     * arguments, while the composed plan's hooks then see the rewritten values. Weaving the body
     * twice is not an option — the hooks would fire twice — so the two are emitted in one visitor.
     */
    private final Plan then;

    /**
     * Creates a plan directly; the named factories cover the common shapes.
     *
     * @param methodName the method name to weave
     * @param methodDescriptor the exact descriptor, or null for any
     * @param hookOwner the internal name of the hook holder
     * @param mode which protocol parts to emit
     */
    public Plan(String methodName, String methodDescriptor, String hookOwner, Mode mode) {
      this(methodName, methodDescriptor, hookOwner, mode,
          new HookNames(ENTER, EXIT, THROWABLE));
    }

    /**
     * Creates a plan whose hooks are named by the holder rather than by the engine's defaults.
     *
     * @param methodName the method name to weave
     * @param methodDescriptor the exact descriptor, or null for any
     * @param hookOwner the internal name of the hook holder
     * @param mode which protocol parts to emit
     * @param hookNames the hook method names the holder offers
     */
    public Plan(
        String methodName,
        String methodDescriptor,
        String hookOwner,
        Mode mode,
        HookNames hookNames) {
      this(methodName, methodDescriptor, hookOwner, mode, hookNames, null);
    }

    /**
     * Creates a plan with a follow-on plan.
     *
     * @param methodName the method name to weave
     * @param methodDescriptor the exact descriptor, or null for any
     * @param hookOwner the internal name of the hook holder
     * @param mode which protocol parts to emit
     * @param hookNames the hook method names the holder offers
     * @param then a plan to run after this one, or null
     */
    public Plan(
        String methodName,
        String methodDescriptor,
        String hookOwner,
        Mode mode,
        HookNames hookNames,
        Plan then) {
      this.methodName = methodName;
      this.methodDescriptor = methodDescriptor;
      this.hookOwner = hookOwner;
      this.mode = mode;
      this.hookNames = hookNames;
      this.then = then;
    }

    /**
     * The follow-on plan for the same method, or null.
     *
     * @return the composed plan
     */
    public Plan then() {
      return then;
    }

    /**
     * The hook names this plan uses.
     *
     * @return the entry, exit and throwable hook names
     */
    public HookNames hookNames() {
      return hookNames;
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

    /**
     * A plan whose enter hook returns a value the exit and throwable hooks receive.
     *
     * @param name the method name to weave
     * @param hookOwner the internal name of the hook holder
     * @return a plan with the carry protocol
     */
    public static Plan forCarry(String name, String hookOwner) {
      return new Plan(name, null, hookOwner, Mode.CARRY);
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

    /**
     * A stable, value-only fingerprint of everything this plan puts into the class file.
     *
     * <p>This is what lets a caller answer "would re-weaving this class emit the same bytes?". The
     * plan carries no interceptor identity: the hooks read the registry at call time, so a new
     * interceptor on an already-woven method produces the same plan. If the fingerprint of the
     * current plans equals the one recorded at the last weave, the bytes are unchanged and the JVM
     * would have to throw away compiled code for nothing.
     *
     * @return a fingerprint that is equal exactly when the emitted bytecode would be equal
     */
    public String signature() {
      return signature(new StringBuilder()).toString();
    }

    private StringBuilder signature(StringBuilder out) {
      out.append(methodName).append('|')
          .append(methodDescriptor).append('|')
          .append(hookOwner).append('|')
          .append(mode).append('|')
          .append(hookNames.identity).append('|')
          .append(hookNames.enter).append(',').append(hookNames.exit).append(',')
          .append(hookNames.throwable).append(',').append(hookNames.skipCheck);
      if (then != null) {
        out.append("->");
        then.signature(out);
      }
      return out;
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

  /**
   * The name of the hook that classifies an enter result.
   *
   * @see HookNames#skipCheck
   */
  public static final String SKIP_CHECK = "hookSkipCheck";

  /**
   * The hook that returns the value a suppressed target must return.
   *
   * <p>Read once per suppression, and it clears its thread-local slot as it does.
   */
  public static final String SUPPRESSED_VALUE_HOOK = "hookSuppressedValue";

  /**
   * Hook names a plan can carry when the holder does not use the conventional trio.
   *
   * <p>The engine's default names are the bare protocol steps; a holder that offers several
   * protocols (one pair per join-point shape) names each pair after the shape instead. Carrying
   * the names on the plan keeps the engine from having to know which shape a caller picked.
   */
  public static final class HookNames {
    /** The entry hook. */
    public final String enter;
    /** The exit hook. */
    public final String exit;
    /** The throwable hook. */
    public final String throwable;

    /**
     * The hook that classifies an enter result: true when the body must be skipped.
     *
     * <p>Default {@code skipCheck}. A holder that has no such method is only ever woven in a mode
     * that does not consult it.
     */
    public final String skipCheck;

    /**
     * How the woven code tells the hook which class it is running in: {@link #IDENTITY_NAME} pushes
     * the class's internal name as a {@code String}, {@link #IDENTITY_CLASS} pushes the class itself
     * as a {@code Class} constant.
     *
     * <p>The name form costs the hook a class lookup on every call. A hook that needs the real
     * class — every shape that dispatches a pointcut — had to resolve it from the name, and
     * {@code Class.forName} through the thread context loader was measured at ~165 ns per call, a
     * fifth of the whole hooked invocation. The {@code Class} form embeds the identity the hook
     * needs as an {@code ldc} constant; the JVM resolves it once at link time, on whatever loader
     * defined the woven class, which is the one the hook's dispatch must key on. That makes it
     * both cheaper and correct for a generated or isolated class, which a name cannot address.
     *
     * <p>Default {@link #IDENTITY_NAME} so a custom holder that only offers the name signatures
     * keeps working unchanged.
     */
    public final String identity;

    /**
     * Creates a hook-name trio with the default skip check and the name identity.
     *
     * @param enter the entry hook name
     * @param exit the exit hook name
     * @param throwable the throwable hook name
     */
    public HookNames(String enter, String exit, String throwable) {
      this(enter, exit, throwable, MethodWeaver.SKIP_CHECK, MethodWeaver.IDENTITY_NAME);
    }

    /**
     * Creates a hook-name set with an explicit skip check and the name identity.
     *
     * @param enter the entry hook name
     * @param exit the exit hook name
     * @param throwable the throwable hook name
     * @param skipCheck the hook that decides whether the enter result means "skip the body"
     */
    public HookNames(String enter, String exit, String throwable, String skipCheck) {
      this(enter, exit, throwable, skipCheck, MethodWeaver.IDENTITY_NAME);
    }

    /**
     * Creates a hook-name set with an explicit skip check and identity form.
     *
     * @param enter the entry hook name
     * @param exit the exit hook name
     * @param throwable the throwable hook name
     * @param skipCheck the hook that decides whether the enter result means "skip the body"
     * @param identity {@link #IDENTITY_NAME} or {@link #IDENTITY_CLASS}
     */
    public HookNames(
        String enter, String exit, String throwable, String skipCheck, String identity) {
      this.enter = enter;
      this.exit = exit;
      this.throwable = throwable;
      this.skipCheck = skipCheck;
      this.identity =
          IDENTITY_CLASS.equals(identity) ? IDENTITY_CLASS : IDENTITY_NAME;
    }

    /** @return true when the woven code pushes the class name rather than the class */
    public boolean identityIsName() {
      return IDENTITY_NAME.equals(identity);
    }
  }

  /** The identity form that pushes the class's internal name as a {@code String}. */
  public static final String IDENTITY_NAME = "name";

  /** The identity form that pushes the class itself as a {@code Class} constant. */
  public static final String IDENTITY_CLASS = "class";

  /** Descriptor of an enter hook whose first identity parameter is the class name. */
  public static final String ENTER_BY_NAME =
      "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;"
          + "[Ljava/lang/Object;)Ljava/lang/Object;";

  /** Descriptor of the same enter hook with the class itself in place of its name. */
  public static final String ENTER_BY_CLASS =
      "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;"
          + "[Ljava/lang/Object;)Ljava/lang/Object;";

  /** Descriptor of the exit hook, name identity (the class name is the second parameter). */
  public static final String EXIT_BY_NAME =
      "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/Throwable;Ljava/lang/Object;"
          + "Ljava/lang/String;Ljava/lang/String;)[Ljava/lang/Object;";

  /**
   * Descriptor of the exit hook, class identity: the class constant replaces the class name in
   * the same position, so the exit protocol and its hook keep one arity.
   */
  public static final String EXIT_BY_CLASS =
      "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/Throwable;Ljava/lang/Object;"
          + "Ljava/lang/String;Ljava/lang/String;)[Ljava/lang/Object;";

  /** Descriptor of the throwable hook, name identity. */
  public static final String THROWABLE_BY_NAME =
      "(Ljava/lang/Object;Ljava/lang/Throwable;Ljava/lang/String;Ljava/lang/String;"
          + "Ljava/lang/String;)Ljava/lang/Throwable;";

  /** Descriptor of the throwable hook, class identity (the class constant replaces the name). */
  public static final String THROWABLE_BY_CLASS =
      "(Ljava/lang/Object;Ljava/lang/Throwable;Ljava/lang/Class;"
          + "Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Throwable;";

  /** Diagnostics switch for inspecting the emitted stack map while developing the weaver. */
  private static final boolean DEBUG_FRAMES =
      Boolean.getBoolean("weavergirl.weave.debugFrames");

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
    // Constructed with the reader so the existing constant pool is preserved: a retransform
    // redefines a class that is already loaded, and re-mapping every constant is a change the
    // verifier did not need to see.
    ClassWriter writer =
        new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES) {
          @Override
          protected String getCommonSuperClass(String typeA, String typeB) {
            // Never load the classes being rewritten (a class mid-definition cannot be looked up
            // without "attempted duplicate class definition"), but do not over-collapse either: a
            // pair the verifier expects to stay narrow (a Throwable and its subclass) merged to
            // Object is a Bad-type-on-operand-stack at the next invoke. ClassFileMetadata reads
            // the hierarchy from the class files, which is precise for anything on the class path
            // and safely Object for anything it cannot read.
            return ClassFileMetadata.commonSuperType(
                typeA, typeB, Thread.currentThread().getContextClassLoader());
          }
        };
    // Pre-read each method's local count: the engine's own locals must sit past every slot the
    // original body uses, and that number is only visible before the visitor runs.
    java.util.Map<String, Integer> maxLocalsByMethod = new java.util.HashMap<>();
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          @Override
          public MethodVisitor visitMethod(
              int access, String name, String descriptor, String signature, String[] exceptions) {
            final String key = name + descriptor;
            return new MethodVisitor(Opcodes.ASM9) {
              @Override
              public void visitMaxs(int maxStack, int maxLocals) {
                maxLocalsByMethod.put(key, maxLocals);
              }
            };
          }
        },
        ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
    Weaver adapter = new Weaver(writer, plans, maxLocalsByMethod);
    // EXPAND_FRAMES: read the existing frames in their expanded form so the writer can rebuild a
    // consistent StackMapTable for the methods it rewrites. COMPUTE_FRAMES on the writer then
    // regenerates the frames of the changed methods only; methods the weaver does not touch keep
    // the frames they came with.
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
    /** The internal name of the class being woven, for hooks that need to identify it. */
    private String owner = "";

    /** True when this class is a generated type (lambda body, CGLIB proxy) a wildcard must not hit. */
    private boolean generatedType;
    /** Local counts of the original methods, so the engine's locals start past them. */
    private final java.util.Map<String, Integer> maxLocalsByMethod;
    boolean wovenAnything;

    Weaver(ClassVisitor next, List<Plan> plans, java.util.Map<String, Integer> maxLocalsByMethod) {
      super(Opcodes.ASM9, next);
      this.maxLocalsByMethod = maxLocalsByMethod;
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
    public void visit(
        int version,
        int access,
        String name,
        String signature,
        String superName,
        String[] interfaces) {
      // Remember the class name: a method's hooks receive it as the constant that lets them look
      // the pointcut up, and the method visitor would otherwise have no way to know it. A generated
      // type is one a wildcard plan must not select (see SelfTransformer.isGeneratedType); a plan
      // that names it explicitly still applies.
      this.owner = name;
      this.generatedType = SelfTransformer.isGeneratedType(name);
      super.visit(version, access, name, signature, superName, interfaces);
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor next = super.visitMethod(access, name, descriptor, signature, exceptions);
      if ((access & Opcodes.ACC_ABSTRACT) != 0) {
        // No body to weave. Constructors and static initializers are handled by the caller's choice
        // of plans, not here: their shapes differ enough that one generic body rewrite is wrong.
        return next;
      }
      if ((access & Opcodes.ACC_NATIVE) != 0) {
        // A native method has no body, so the weave has nothing to wrap. Rewriting it as a Java
        // method plus a native proxy — the trick jvm-sandbox uses — only works for a native
        // method whose implementation is registered under that name (a library that ships JNI
        // symbols for a renamed method loses its binding). The engine therefore leaves native
        // methods alone unless the caller explicitly opts in; see NativeMethodWeaver.
        return next;
      }
      List<Plan> candidates = byName.get(name);
      if (candidates == null && wildcard.isEmpty()) {
        return next;
      }
      List<Plan> matching = new ArrayList<>(1);
      if (!generatedType && !SelfTransformer.isProtectedJoinPoint(name, descriptor, access)) {
        // A wildcard plan must not select a generated type (its body is dispatched by the VM or is
        // a proxy over the real method) nor the process entry point (a hook there decides whether
        // the application runs at all). An explicit plan for those is still honoured below.
        for (Plan plan : wildcard) {
          if (plan.methodDescriptor == null || plan.methodDescriptor.equals(descriptor)) {
            matching.add(plan);
          }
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
      // A method selected by more than one plan is woven once, because weaving the same body
      // twice would call the hooks twice per invocation. The rewrite plan wins: it changes the
      // arguments before the body runs, and every later protocol must see the rewritten values.
      Plan chosen = matching.get(0);
      for (Plan candidate : matching) {
        if (candidate.mode() == Mode.REWRITE_ARGUMENTS) {
          chosen = candidate;
          break;
        }
      }
      Integer originalMaxLocals = maxLocalsByMethod.get(name + descriptor);
      return new WeavingMethodVisitor(
          next, chosen, access, descriptor, name, owner,
          originalMaxLocals == null ? -1 : originalMaxLocals);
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
      return new WeavingMethodVisitor(
          next, plan, access, descriptor, actualMethodName, actualClassInternalName,
          actualMaxLocals);
    }

    private String actualMethodName = "";
    private String actualClassInternalName = "";
    private int actualMaxLocals = -1;

    /** Names the method so the emitted hooks can receive it as a constant. */
    MethodVisitorFactory withName(String name) {
      this.actualMethodName = name;
      return this;
    }

    /** Names the owning class so a catch hook can identify the method. */
    MethodVisitorFactory withClass(String internalName) {
      this.actualClassInternalName = internalName;
      return this;
    }

    /** The method's original local count, so the engine's locals sit past it. */
    MethodVisitorFactory withMaxLocals(int maxLocals) {
      this.actualMaxLocals = maxLocals;
      return this;
    }
  }

  /** Emits the enter / exit / throwable calls around one method body. */
  private static final class WeavingMethodVisitor extends MethodVisitor {
    private final Plan plan;
    private final Label tryStart = new Label();
    /** Where a skipped CARRY body jumps; sits after the body, before tryEnd. */
    private final Label skipTarget = new Label();

    private final Label tryEnd = new Label();
    private final Label handler = new Label();
    /** Where CATCH mode jumps to return the method's default value after swallowing an exception. */
    private final Label swallowReturn = new Label();
    /** Local holding the caught Throwable, past every parameter. */
    private final int throwableSlot;
    /** Local holding the value an enter hook returned, for the CARRY mode. */
    private final int carrySlot;
    /** True when this constructor's enter hook still has to be emitted after its super call. */
    private boolean constructorsAwaitingEnter;

    /**
     * The plan whose enter/exit protocol is active, when it differs from {@link #plan}.
     *
     * <p>A rewrite plan composes with a follow-on protocol: the rewrite runs first, then the
     * follow-on's hooks. Everything after that point behaves as if the follow-on were the plan.
     */
    private Plan composed;

    /** The plan driving the enter/exit/throwable protocol right now. */
    private Plan active() {
      return composed != null ? composed : plan;
    }

    /** Locals the catch handler uses to hold the hook's answer and its return value. */
    private final int catchResultSlot;
    private final int catchValueSlot;
    /** First free local for the return-value temporaries. */
    private final int returnSlotBase;
    private final int access;
    private final String descriptor;
    /** The name of the method being woven; hooks receive it as a constant. */
    private String methodName;
    /** The internal name of the owning class, so catch hooks can identify the method. */
    private String classInternalName;
    /** The internal name of the class being woven, used as the frame type of slot 0. */
    private String thisType;
    private boolean entered;
    private int returnSlotCount;

    WeavingMethodVisitor(
        MethodVisitor next,
        Plan plan,
        int access,
        String descriptor,
        String methodName,
        String classInternalName,
        int originalMaxLocals) {
      super(Opcodes.ASM9, next);
      this.plan = plan;
      this.access = access;
      this.descriptor = descriptor;
      this.methodName = methodName;
      this.classInternalName = classInternalName;
      this.isConstructor = "<init>".equals(methodName);
      this.isTypeInitializer = "<clinit>".equals(methodName);
      this.thisType = classInternalName;
      // Locals are allocated past EVERY slot the original body already uses, not just past the
      // parameters: a body with its own wide locals (a long held in two slots, a loop counter)
      // occupies slots beyond the arguments, and reusing one of those overwrites the method's own
      // state — which the verifier reports as a type error at a later instruction.
      int slots = originalMaxLocals;
      if (originalMaxLocals < 0) {
        slots = ((access & Opcodes.ACC_STATIC) != 0) ? 0 : 1;
        for (Type argument : Type.getArgumentTypes(descriptor)) {
          slots += argument.getSize();
        }
      }
      this.throwableSlot = slots;
      this.carrySlot = slots + 1;
      this.argumentArraySlot = slots + 2;
      this.catchResultSlot = slots + 3;
      this.catchValueSlot = slots + 4;
      this.returnSlotBase = slots + 5;
    }

    /** Local holding the hook's {@code Object[]} of arguments in REWRITE_ARGUMENTS mode. */
    private int argumentArraySlot;

    /**
     * Whether this method's hooks receive the class itself rather than its name.
     *
     * <p>Only the two join-point shapes whose hook runs on every request use the class constant: the
     * carry protocol (an ordinary method) and the catch protocol (the exceptional exit). A
     * constructor and a class initializer keep the name form: they run once per object or class,
     * so a per-call class lookup there is not on a hot path.
     */
    private boolean identityByClass() {
      if (active().hookNames().identityIsName()) {
        return false;
      }
      Mode mode = active().mode();
      return mode == Mode.CARRY || mode == Mode.CATCH;
    }

    /**
     * Pushes the identity of the class being woven, in the form the plan's {@link HookNames} asks
     * for: its internal name as a {@code String}, or the class itself as an {@code ldc} constant.
     */
    private void pushIdentity() {
      if (!identityByClass()) {
        super.visitLdcInsn(classInternalName == null ? "" : classInternalName);
      } else {
        super.visitLdcInsn(
            org.objectweb.asm.Type.getObjectType(
                classInternalName == null ? "" : classInternalName));
      }
    }

    /** Pushes an {@code Object[]} of the method's arguments, boxed. */
    private void pushArgumentsArray() {
      Type[] argumentTypes = Type.getArgumentTypes(descriptor);
      super.visitIntInsn(Opcodes.BIPUSH, argumentTypes.length);
      super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
      int localSlot = ((access & Opcodes.ACC_STATIC) != 0) ? 0 : 1;
      for (int i = 0; i < argumentTypes.length; i++) {
        Type argumentType = argumentTypes[i];
        super.visitInsn(Opcodes.DUP);
        super.visitIntInsn(Opcodes.BIPUSH, i);
        super.visitVarInsn(argumentType.getOpcode(Opcodes.ILOAD), localSlot);
        box(argumentType);
        super.visitInsn(Opcodes.AASTORE);
        localSlot += argumentType.getSize();
      }
    }

    /**
     * Emits the argument-rewrite sequence: box every argument into a fresh {@code Object[]}, call
     * the hook with it, then read each element back out and store it into the parameter slot.
     *
     * <p>The boxing is per invocation, which is why this mode is only selected for hooks that
     * rewrite input — the caller has already decided the call is rare enough to afford it.
     */
    private void emitArgumentRewrite() {
      if (active().mode() != Mode.REWRITE_ARGUMENTS && active().mode() != Mode.FIELD_ACCESSOR) {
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
      // enter(className, methodName, descriptor, arguments); for a field accessor the hook also
      // returns the state the exit phase needs, so its result is stored in the carry slot.
      super.visitLdcInsn(classInternalName == null ? "" : classInternalName);
      super.visitLdcInsn(methodName == null ? "<unknown>" : methodName);
      super.visitLdcInsn(descriptor);
      super.visitVarInsn(Opcodes.ALOAD, argumentArraySlot);
      if (plan.mode() == Mode.FIELD_ACCESSOR) {
        // A field accessor also needs its receiver: a static field has none, and the switch below
        // mirrors what the advice's optional @Advice.This does.
        if ((access & Opcodes.ACC_STATIC) == 0) {
          super.visitVarInsn(Opcodes.ALOAD, 0);
        } else {
          super.visitInsn(Opcodes.ACONST_NULL);
        }
        super.visitMethodInsn(
            Opcodes.INVOKESTATIC, plan.hookOwner(), plan.hookNames().enter,
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;"
                + "Ljava/lang/Object;)Ljava/lang/Object;", false);
        super.visitVarInsn(Opcodes.ASTORE, carrySlot);
      } else {
        super.visitMethodInsn(
            Opcodes.INVOKESTATIC, plan.hookOwner(), plan.hookNames().enter,
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)V", false);
      }
      // Write the array back into the parameter slots, unboxing each element.
      emitArgumentArrayWriteBack(argumentArraySlot);
    }

    /**
     * Reads every element of the boxed argument array at {@code arraySlot} back into the method's
     * parameter slots, unboxing each. Shared by the two sequences that call the enter hook with an
     * {@code Object[]}: the argument rewrite at visitCode and the field accessor's deferred enter.
     *
     * <p>The array slot is a parameter because the two sequences keep it in the same local
     * ({@link #argumentArraySlot}), but the write-back itself must not depend on that being so.
     */
    private void emitArgumentArrayWriteBack(int arraySlot) {
      Type[] argumentTypes = Type.getArgumentTypes(descriptor);
      int localSlot = ((access & Opcodes.ACC_STATIC) != 0) ? 0 : 1;
      for (int i = 0; i < argumentTypes.length; i++) {
        Type argumentType = argumentTypes[i];
        super.visitVarInsn(Opcodes.ALOAD, arraySlot);
        super.visitIntInsn(Opcodes.BIPUSH, i);
        super.visitInsn(Opcodes.AALOAD);
        unbox(argumentType);
        super.visitVarInsn(argumentType.getOpcode(Opcodes.ISTORE), localSlot);
        localSlot += argumentType.getSize();
      }
    }

    /**
     * The field accessor's deferred enter, called from {@link #enterOnce} on the constructor path.
     *
     * <p>What runs here is the tail half of {@link #emitArgumentRewrite}: the boxed argument array
     * has been built by {@link #pushArgumentsArray} and handed to the hook together with the
     * receiver; this phase reads it back into the parameter slots so a hook that changed the write
     * value is honoured. A getter has no arguments, so for it the loop is empty and this is a
     * no-op, which is correct.
     */
    private void emitFieldAccessorRewriteBack(int arraySlot) {
      Type[] argumentTypes = Type.getArgumentTypes(descriptor);
      int localSlot = ((access & Opcodes.ACC_STATIC) != 0) ? 0 : 1;
      for (int i = 0; i < argumentTypes.length; i++) {
        Type argumentType = argumentTypes[i];
        super.visitVarInsn(Opcodes.ALOAD, arraySlot);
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

    /**
     * Whether the method is a constructor. A constructor must call {@code super()} (or another
     * constructor) before touching {@code this}, and the verifier enforces it: emitting the enter
     * hook at visitCode would run before that call, and a hook that passes the receiver to Java
     * code fails with "Bad local variable type" because slot 0 is not yet initialized.
     */
    private boolean isConstructor;

    /** Whether the method is a class initializer. Neither {@code <init>} nor {@code <clinit>} can
     * sit inside a try/catch: the verifier rejects a handler that starts before super() has run
     * ({@code uninitializedThis}), and a class initializer has no frame to guard. */
    private boolean isTypeInitializer;

    @Override
    public void visitCode() {
      // The enter hook goes at visitCode, which is the one point guaranteed to precede the whole
      // body. Inserting it lazily at the first instruction is wrong: the first instruction may
      // already be inside a branch (an `if` whose condition was consumed), and the hook would end
      // up only on one path — measured as one enter for a method called twice.
      super.visitCode();
      if (plan.mode() == Mode.REWRITE_ARGUMENTS || plan.mode() == Mode.FIELD_ACCESSOR) {
        if (isConstructor) {
          // The arguments are not yet assignable before super() runs; the rewrite is emitted after
          // the super call instead.
          constructorsAwaitingEnter = true;
          return;
        }
        emitArgumentRewrite();
        if (plan.mode() == Mode.REWRITE_ARGUMENTS && plan.then() != null) {
          // The rewrite changed the arguments; the composed protocol's hooks must now run, and see
          // those rewritten values. Its mode decides what is emitted from here on.
          composed = plan.then();
          enterOnce();
        }
        return;
      }
      if (active().mode() == Mode.CATCH) {
        // The catch protocol only observes the exceptional exit; the enter call would be an extra
        // hook the caller never asked for.
        //
        // A constructor or class initializer is skipped entirely: the verifier refuses a handler
        // that begins before super() has run ("Current frame's flags are not assignable to stack
        // map frame's", uninitializedThis), and a class initializer body cannot be guarded at all.
        // A catch pointcut is about "a method threw"; the constructor that assigns fields and the
        // static block that fills statics are not where an application failure is observed. The
        // plan is still present, so the class is woven and every ordinary method gets the handler.
        if (isConstructor || isTypeInitializer) {
          entered = false;
          return;
        }
        // The try range still needs its start label.
        entered = true;
        super.visitLabel(tryStart);
        return;
      }
      if (active().mode() != Mode.EXIT_ONLY) {
        if (isConstructor && (active().mode() == Mode.CARRY || active().mode() == Mode.NO_THROWABLE)) {
          // The enter hook passes `this`, which the verifier forbids before the super() call.
          constructorsAwaitingEnter = true;
        } else {
          enterOnce();
        }
      }
    }

    private void enterOnce() {
      if (entered) {
        return;
      }
      entered = true;
      if (active().mode() == Mode.NO_THROWABLE && isConstructor) {
        // A constructor has a receiver and arguments like any method, so it uses the full enter
        // protocol; only the try/catch is omitted.
        super.visitLdcInsn(classInternalName == null ? "" : classInternalName);
        super.visitLdcInsn(methodName == null ? "<unknown>" : methodName);
        super.visitLdcInsn(descriptor);
        super.visitVarInsn(Opcodes.ALOAD, 0);
        pushArgumentsArray();
        super.visitMethodInsn(
            Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().enter,
            ENTER_BY_NAME, false);
        super.visitVarInsn(Opcodes.ASTORE, carrySlot);
      } else if (active().mode() == Mode.NO_THROWABLE) {
        // The static-initializer pair: enter(className), exit(carried). A class initializer has no
        // arguments and its receiver is the class.
        super.visitLdcInsn(classInternalName == null ? "" : classInternalName);
        super.visitMethodInsn(
            Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().enter,
            "(Ljava/lang/String;)Ljava/lang/Object;", false);
        super.visitVarInsn(Opcodes.ASTORE, carrySlot);
      } else if (active().mode() == Mode.CARRY) {
        // The enter hook returns the state exit needs and receives the method identity plus the
        // receiver and arguments. The identity is the class itself as a constant (an ldc of the
        // class's own type is legal in its own bytecode, and the JVM links it on the loader that
        // defined the class — the exact loader the dispatch must key on), or its name for a holder
        // that only offers the name signatures.
        pushIdentity();
        super.visitLdcInsn(methodName == null ? "<unknown>" : methodName);
        super.visitLdcInsn(descriptor);
        if ((access & Opcodes.ACC_STATIC) == 0) {
          super.visitVarInsn(Opcodes.ALOAD, 0);
        } else {
          super.visitInsn(Opcodes.ACONST_NULL);
        }
        pushArgumentsArray();
        super.visitMethodInsn(
            Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().enter,
            identityByClass() ? ENTER_BY_CLASS : ENTER_BY_NAME, false);
        super.visitVarInsn(Opcodes.ASTORE, carrySlot);
        // skipOn: the hook's answer means "skip the body" only when it is a skip signal, not merely
        // non-null. A normal enter returns the carrier that exit needs, so testing for null would
        // skip every call — the engine asks the hook to classify its own answer instead.
        super.visitVarInsn(Opcodes.ALOAD, carrySlot);
        super.visitMethodInsn(
            Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().skipCheck,
            "(Ljava/lang/Object;)Z", false);
        super.visitJumpInsn(Opcodes.IFNE, skipTarget);
        super.visitLabel(tryStart);
      } else if (active().mode() == Mode.ENTER_ONLY) {
        super.visitLdcInsn(classInternalName == null ? "" : classInternalName);
        super.visitLdcInsn(methodName == null ? "<unknown>" : methodName);
        super.visitLdcInsn(descriptor);
        super.visitMethodInsn(
            Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().enter,
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V", false);
      } else if (active().mode() == Mode.FIELD_ACCESSOR) {
        // The field accessor's enter is the five-argument carry protocol, not the no-argument one.
        // It normally runs from emitArgumentRewrite at visitCode, but a constructor has to defer
        // it until after super(): that path lands here through the constructor-awaiting hook, and
        // falling through to the else branch would emit a no-arguments call to a five-parameter
        // method (NoSuchMethodError the first time the accessor runs).
        //
        // pushArgumentsArray builds a fresh Object[] — but it leaves it on the stack, so store it
        // in the slot the write-back reads from (the same local emitArgumentRewrite uses). Doing
        // that here rather than at visitCode is the point: a constructor cannot pass `this` before
        // super(), so the whole enter is deferred to this path.
        pushArgumentsArray();
        super.visitVarInsn(Opcodes.ASTORE, argumentArraySlot);
        super.visitLdcInsn(classInternalName == null ? "" : classInternalName);
        super.visitLdcInsn(methodName == null ? "<unknown>" : methodName);
        super.visitLdcInsn(descriptor);
        super.visitVarInsn(Opcodes.ALOAD, argumentArraySlot);
        if ((access & Opcodes.ACC_STATIC) == 0) {
          super.visitVarInsn(Opcodes.ALOAD, 0);
        } else {
          super.visitInsn(Opcodes.ACONST_NULL);
        }
        super.visitMethodInsn(
            Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().enter,
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;"
                + "Ljava/lang/Object;)Ljava/lang/Object;", false);
        super.visitVarInsn(Opcodes.ASTORE, carrySlot);
        emitFieldAccessorRewriteBack(argumentArraySlot);
      } else {
        super.visitMethodInsn(
            Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().enter, noArgVoid(), false);
        if (active().mode() == Mode.STANDARD) {
          // Same reasoning as CARRY: the guard starts after the enter hook, so the handler frame
          // is derived from a state that already has every local it needs.
          super.visitLabel(tryStart);
        }
      }
      if (active().mode() == Mode.CATCH) {
        super.visitLabel(tryStart);
      }
    }

    @Override
    public void visitMethodInsn(
        int opcode, String owner, String name, String descriptor, boolean isInterface) {
      super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
      if (constructorsAwaitingEnter && opcode == Opcodes.INVOKESPECIAL && "<init>".equals(name)) {
        // The super() (or this()) call has completed, so the receiver is valid for the verifier
        // and the enter hook can run. Emitting it here puts it after that call and before the rest
        // of the body, which is exactly where the advice would have inlined it.
        constructorsAwaitingEnter = false;
        enterOnce();
      }
    }

    @Override
    public void visitInsn(int opcode) {
      // Some producers emit an instruction before visitCode; the enter hook still has to land
      // before the body, so it is also attempted here (enterOnce is idempotent). REWRITE_ARGUMENTS
      // has already emitted its call at visitCode and must not also emit the no-argument one.
      if (active().mode() != Mode.EXIT_ONLY
          && active().mode() != Mode.REWRITE_ARGUMENTS
          && active().mode() != Mode.CATCH
          && active().mode() != Mode.FIELD_ACCESSOR) {
        enterOnce();
      }
      if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN
          && plan.mode() == Mode.FIELD_ACCESSOR) {
        // The accessor's read: hand the value to the hook, which may replace it.
        Type returnType = Type.getReturnType(descriptor);
        if (returnType.getSort() != Type.VOID) {
          // The value is on the stack here; box it in place, hand the carry and the read value to
          // the hook, unbox the answer and leave it where RETURN expects it.
          box(returnType);
          super.visitVarInsn(Opcodes.ALOAD, carrySlot);
          super.visitInsn(Opcodes.SWAP);
          super.visitLdcInsn(classInternalName == null ? "" : classInternalName);
          super.visitLdcInsn(methodName == null ? "<unknown>" : methodName);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().exit,
              "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)"
                  + "Ljava/lang/Object;", false);
          unbox(returnType);
        }
      }
      if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN
          && (active().mode() == Mode.STANDARD
              || active().mode() == Mode.NO_THROWABLE
              || active().mode() == Mode.EXIT_ONLY
              || active().mode() == Mode.CARRY)) {
        if (active().mode() == Mode.CARRY) {
          // exit(carried, className, throwable, returned, methodName, descriptor) — the exit
          // protocol needs the method identity and the result, not just the carried state.
          int slot = -1;
          if (opcode != Opcodes.RETURN) {
            slot = returnSlotBase + returnSlotCount++;
            super.visitVarInsn(storeOpcode(opcode), slot);
          }
          super.visitVarInsn(Opcodes.ALOAD, carrySlot);
          if (identityByClass()) {
            // The class the enter hook received travels inside the carried state; exit receives
            // the class constant again only to keep the arity the name form has.
            pushIdentity();
            super.visitInsn(Opcodes.ACONST_NULL);
            if (slot >= 0) {
              super.visitVarInsn(loadOpcode(opcode), slot);
              box(Type.getReturnType(descriptor));
            } else {
              super.visitInsn(Opcodes.ACONST_NULL);
            }
            super.visitLdcInsn(methodName == null ? "<unknown>" : methodName);
            super.visitLdcInsn(descriptor);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().exit,
                EXIT_BY_CLASS, false);
          } else {
            super.visitLdcInsn(classInternalName == null ? "" : classInternalName);
            super.visitInsn(Opcodes.ACONST_NULL);
            if (slot >= 0) {
              super.visitVarInsn(loadOpcode(opcode), slot);
              box(Type.getReturnType(descriptor));
            } else {
              super.visitInsn(Opcodes.ACONST_NULL);
            }
            super.visitLdcInsn(methodName == null ? "<unknown>" : methodName);
            super.visitLdcInsn(descriptor);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().exit,
                EXIT_BY_NAME, false);
          }
          // [0] throwable, [1] return value. An after hook may set a throwable on a call that
          // did not throw (@Timeout does exactly that); the caller must see it instead of the
          // overdue return value.
          super.visitVarInsn(Opcodes.ASTORE, catchResultSlot);
          super.visitVarInsn(Opcodes.ALOAD, catchResultSlot);
          super.visitInsn(Opcodes.ICONST_0);
          super.visitInsn(Opcodes.AALOAD);
          Label noExitThrowable = new Label();
          super.visitJumpInsn(Opcodes.IFNULL, noExitThrowable);
          super.visitVarInsn(Opcodes.ALOAD, catchResultSlot);
          super.visitInsn(Opcodes.ICONST_0);
          super.visitInsn(Opcodes.AALOAD);
          super.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Throwable");
          super.visitInsn(Opcodes.ATHROW);
          super.visitLabel(noExitThrowable);
          if (slot >= 0) {
            super.visitVarInsn(Opcodes.ALOAD, catchResultSlot);
            super.visitInsn(Opcodes.ICONST_1);
            super.visitInsn(Opcodes.AALOAD);
            unbox(Type.getReturnType(descriptor));
          }
        } else if (active().mode() == Mode.NO_THROWABLE) {
          int slot = -1;
          if (opcode != Opcodes.RETURN) {
            slot = returnSlotBase + returnSlotCount++;
            super.visitVarInsn(storeOpcode(opcode), slot);
          }
          if (isConstructor) {
            // A constructor's after callbacks need the object itself. The exit receives the carried
            // state and the declaring class, the same shape it had before the identity form.
            super.visitVarInsn(Opcodes.ALOAD, carrySlot);
            super.visitLdcInsn(classInternalName == null ? "" : classInternalName);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().exit,
                "(Ljava/lang/Object;Ljava/lang/String;)V", false);
          } else {
            super.visitVarInsn(Opcodes.ALOAD, carrySlot);
            super.visitMethodInsn(
                Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().exit,
                "(Ljava/lang/Object;)V", false);
          }
          if (slot >= 0) {
            super.visitVarInsn(loadOpcode(opcode), slot);
          }
        } else if (opcode == Opcodes.RETURN) {
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().exit, noArgVoid(), false);
        } else {
          // The return value is already on the stack; calling the hook would push onto it.
          int slot = returnSlotBase + returnSlotCount++;
          super.visitVarInsn(storeOpcode(opcode), slot);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().exit, noArgVoid(), false);
          super.visitVarInsn(loadOpcode(opcode), slot);
        }
      }
      super.visitInsn(opcode);
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
      // A constructor's super() call and a class initializer's body cannot live inside a
      // try/catch at the JVM level, so only the modes that ask for a handler get one.
      // The protocol in force is the composed one once a rewrite has handed over, so the handler
      // and the skip tail must be decided from the same plan that emitted them.
      boolean needsHandler =
          active().mode() == Mode.STANDARD
              || active().mode() == Mode.CATCH
              || active().mode() == Mode.CARRY;
      if (entered && needsHandler) {
        // The range has to be registered before the handler label is visited, so the verifier sees
        // the Throwable on the stack where the handler starts.
        // The handler's frame must declare the locals it reads (the carry and the throwable
        // slot). COMPUTE_FRAMES derives locals from the *entry* frame of the method unless the
        // stack map says otherwise, and the entry frame does not contain either slot — so the
        // handler is given an explicit full frame listing them.
        super.visitTryCatchBlock(tryStart, tryEnd, handler, "java/lang/Throwable");
        // tryEnd closes the guarded range at the end of the body; the skip tail must sit after it,
        // or that tail would itself be inside the guard and the handler could catch its own exit
        // call. It is reached only by the enter-time jump, never by falling through.
        super.visitLabel(tryEnd);
        if (active().mode() == Mode.CARRY) {
          super.visitLabel(skipTarget);
          emitCarryExitAndReturn();
        }
        super.visitLabel(handler);
        // The handler runs with every local the body had still live, plus the thrown Throwable on
        // the stack. COMPUTE_FRAMES derives that frame from the body, so the carry local stays
        // readable here; a method whose handler reads a carry MUST keep it in a local, which is
        // why the carry is stored rather than held on the stack across the body.
        super.visitVarInsn(Opcodes.ASTORE, throwableSlot);
        if (active().mode() == Mode.CATCH) {
          emitCatchHandler();
        } else if (active().mode() == Mode.CARRY) {
          emitCarryThrowable();
        } else {
          super.visitVarInsn(Opcodes.ALOAD, throwableSlot);
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().throwable, thThrowable(), false);
          super.visitVarInsn(Opcodes.ALOAD, throwableSlot);
          super.visitInsn(Opcodes.ATHROW);
        }
        // The swallow path returns inside emitCatchHandler; the label stays for the failure case
        // where the hook answered with no value at all.
        if (active().mode() == Mode.CATCH) {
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
    /**
     * The catch protocol's handler.
     *
     * <p>The hook answers with {@code [throwable, returnValue]}: a non-null throwable is thrown
     * instead of the original; a null throwable means the exception was swallowed, and the return
     * value is then whatever the hook put in the second slot (or the method's default when it left
     * it null).
     */
    private void emitCatchHandler() {
      // The hook needs the method it is catching for: dispatch keys off the pointcut, which
      // matches by class and method, so an exception alone cannot select an interceptor.
      pushIdentity();
      super.visitLdcInsn(methodName == null ? "<unknown>" : methodName);
      super.visitLdcInsn(descriptor);
      super.visitVarInsn(Opcodes.ALOAD, throwableSlot);
      super.visitMethodInsn(
          Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().throwable,
          identityByClass()
              ? "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Throwable;)"
                  + "[Ljava/lang/Object;"
              : "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Throwable;)"
                  + "[Ljava/lang/Object;",
          false);
      // [0] throwable, [1] return value
      super.visitVarInsn(Opcodes.ASTORE, catchResultSlot);
      super.visitVarInsn(Opcodes.ALOAD, catchResultSlot);
      super.visitInsn(Opcodes.ICONST_0);
      super.visitInsn(Opcodes.AALOAD);
      Label swallow = new Label();
      super.visitJumpInsn(Opcodes.IFNULL, swallow);
      // Not swallowed: throw the replacement (which may be the original exception).
      super.visitVarInsn(Opcodes.ALOAD, catchResultSlot);
      super.visitInsn(Opcodes.ICONST_0);
      super.visitInsn(Opcodes.AALOAD);
      super.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Throwable");
      super.visitInsn(Opcodes.ATHROW);
      super.visitLabel(swallow);
      // Swallowed: return the hook's value when it supplied one, otherwise the type default.
      Type returnType = Type.getReturnType(descriptor);
      if (returnType.getSort() != Type.VOID) {
        super.visitVarInsn(Opcodes.ALOAD, catchResultSlot);
        super.visitInsn(Opcodes.ICONST_1);
        super.visitInsn(Opcodes.AALOAD);
        super.visitVarInsn(Opcodes.ASTORE, catchValueSlot);
        super.visitVarInsn(Opcodes.ALOAD, catchValueSlot);
        Label useDefault = new Label();
        super.visitJumpInsn(Opcodes.IFNULL, useDefault);
        if (returnType.getSort() == Type.OBJECT || returnType.getSort() == Type.ARRAY) {
          super.visitVarInsn(Opcodes.ALOAD, catchValueSlot);
          super.visitTypeInsn(Opcodes.CHECKCAST, returnType.getInternalName());
          super.visitInsn(Opcodes.ARETURN);
        } else {
          // A primitive slot that the hook left null cannot be unboxed; fall through to the default.
        }
        super.visitLabel(useDefault);
      }
    }

    /** Runs the exit protocol for a skipped body, then returns what the hook asked for. */
    private void emitCarryExitAndReturn() {
      super.visitVarInsn(Opcodes.ALOAD, carrySlot);
      pushIdentity();
      super.visitInsn(Opcodes.ACONST_NULL);
      super.visitInsn(Opcodes.ACONST_NULL);
      super.visitLdcInsn(methodName == null ? "<unknown>" : methodName);
      super.visitLdcInsn(descriptor);
      super.visitMethodInsn(
          Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().exit,
          identityByClass() ? EXIT_BY_CLASS : EXIT_BY_NAME, false);
      super.visitVarInsn(Opcodes.ASTORE, catchResultSlot);
      Type returnType = Type.getReturnType(descriptor);
      if (returnType.getSort() == Type.VOID) {
        super.visitInsn(Opcodes.RETURN);
        return;
      }
      super.visitVarInsn(Opcodes.ALOAD, catchResultSlot);
      super.visitInsn(Opcodes.ICONST_1);
      super.visitInsn(Opcodes.AALOAD);
      Label useDefault = new Label();
      super.visitJumpInsn(Opcodes.IFNULL, useDefault);
      super.visitVarInsn(Opcodes.ALOAD, catchResultSlot);
      super.visitInsn(Opcodes.ICONST_1);
      super.visitInsn(Opcodes.AALOAD);
      unbox(returnType);
      super.visitInsn(returnOpcodeFor(returnType));
      super.visitLabel(useDefault);
      pushDefaultReturnValue();
      super.visitInsn(returnOpcodeFor(returnType));
    }

    /** The carry protocol's exceptional path: the hook gets the carried state and the exception. */
    private void emitCarryThrowable() {
      super.visitVarInsn(Opcodes.ALOAD, carrySlot);
      super.visitVarInsn(Opcodes.ALOAD, throwableSlot);
      pushIdentity();
      super.visitLdcInsn(methodName == null ? "<unknown>" : methodName);
      super.visitLdcInsn(descriptor);
      super.visitMethodInsn(
          Opcodes.INVOKESTATIC, active().hookOwner(), active().hookNames().throwable,
          identityByClass() ? THROWABLE_BY_CLASS : THROWABLE_BY_NAME, false);
      // The hook answers with the exception the caller must see: a retry interceptor replaces the
      // failure with its last attempt's, and a suppressing one answers null (nothing is thrown and
      // the method returns its default).
      super.visitVarInsn(Opcodes.ASTORE, throwableSlot);
      super.visitVarInsn(Opcodes.ALOAD, throwableSlot);
      Label notSuppressed = new Label();
      super.visitJumpInsn(Opcodes.IFNONNULL, notSuppressed);
      Type suppressedReturn = Type.getReturnType(descriptor);
      if (suppressedReturn.getSort() == Type.VOID) {
        super.visitInsn(Opcodes.RETURN);
      } else {
        // Suppressed: the chain may have supplied the value the caller should see (a retry that
        // eventually succeeded, a @FallbackValue); fall back to the type's default when it did not.
        super.visitMethodInsn(
            Opcodes.INVOKESTATIC,
            active().hookOwner(),
            MethodWeaver.SUPPRESSED_VALUE_HOOK,
            "()Ljava/lang/Object;",
            false);
        super.visitVarInsn(Opcodes.ASTORE, catchValueSlot);
        super.visitVarInsn(Opcodes.ALOAD, catchValueSlot);
        Label useDefault = new Label();
        super.visitJumpInsn(Opcodes.IFNULL, useDefault);
        super.visitVarInsn(Opcodes.ALOAD, catchValueSlot);
        unbox(suppressedReturn);
        super.visitInsn(returnOpcodeFor(suppressedReturn));
        super.visitLabel(useDefault);
        pushDefaultReturnValue();
        super.visitInsn(returnOpcodeFor(suppressedReturn));
      }
      super.visitLabel(notSuppressed);
      super.visitVarInsn(Opcodes.ALOAD, throwableSlot);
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
