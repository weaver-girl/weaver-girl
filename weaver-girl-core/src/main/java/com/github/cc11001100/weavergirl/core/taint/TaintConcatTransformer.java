package com.github.cc11001100.weavergirl.core.taint;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.HashMap;
import java.util.Map;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;

/**
 * Rewrites Java 9+ {@code invokedynamic} string concatenation so the result keeps the taint of its
 * arguments. {@code a + b} compiles to {@code StringConcatFactory.makeConcatWithConstants}, which
 * never touches {@code StringBuilder}, so the append/toString advice cannot see it.
 *
 * <p>At every concat call site the arguments are spilled into fresh locals above the method's
 * {@code maxLocals}, the original {@code invokedynamic} runs, and {@link
 * com.github.cc11001100.weavergirl.api.taint.TaintConcat#propagate} receives the result plus a
 * template resolved at transform time and the boxed arguments. Only straight-line code is inserted
 * and no branch target moves, so the original stack map frames stay valid; the rewritten class goes
 * through {@link ClassWriter#COMPUTE_MAXS}.
 *
 * <p>The transformation is idempotent: a class already carrying the helper reference is returned
 * unchanged, which matters because the agent retransforms classes.
 *
 * @since 1.0.0
 */
public final class TaintConcatTransformer implements ClassFileTransformer {

  public static final TaintConcatTransformer INSTANCE = new TaintConcatTransformer();

  private static final String CONCAT_FACTORY = "java/lang/invoke/StringConcatFactory";
  private static final String MAKE_CONCAT = "makeConcat";
  private static final String MAKE_CONCAT_WITH_CONSTANTS = "makeConcatWithConstants";
  private static final String HELPER = "com/github/cc11001100/weavergirl/api/taint/TaintConcat";
  private static final String HELPER_METHOD = "propagate";
  private static final String HELPER_DESCRIPTOR =
      "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;";

  private static final byte[] CONCAT_MARKER = ascii("makeConcat");
  private static final byte[] INTERN_MARKER = ascii("intern");
  private static final byte[] ARRAYCOPY_MARKER = ascii("arraycopy");
  private static final byte[] HELPER_MARKER = ascii("TaintConcat");

  /** {@code String.intern()} is native, so the call site is rewritten instead (see visitMethodInsn). */
  private static final String STRING = "java/lang/String";
  private static final String INTERN = "intern";
  private static final String INTERN_RESULT = "propagateInternResult";
  private static final String INTERN_DESCRIPTOR =
      "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;";

  /**
   * {@code System.arraycopy(Object src, int srcPos, Object dest, int destPos, int length)} is a
   * native method, so no advice runs inside it: a {@code char[]}/{@code byte[]} copied into a fresh
   * array loses every mark on the copy. Rewriting the call site appends one
   * {@code propagateArrayCopy(dest, src, srcPos, srcPos + length)} after the copy, which is the
   * only place the source window is still on the operand stack.
   */
  private static final String SYSTEM = "java/lang/System";
  private static final String ARRAYCOPY = "arraycopy";
  private static final String ARRAYCOPY_DESCRIPTOR =
      "(Ljava/lang/Object;ILjava/lang/Object;II)V";
  private static final String ARRAYCOPY_RESULT = "propagateArrayCopyCall";
  private static final String ARRAYCOPY_RESULT_DESCRIPTOR =
      "(Ljava/lang/Object;Ljava/lang/Object;II)V";
  /** {@code (String)String}: the shape of {@code String::intern} as a functional method. */
  private static final String INTERN_METHOD_REF = "internWithTaint";
  private static final String INTERN_METHOD_REF_DESCRIPTOR = "(Ljava/lang/String;)Ljava/lang/String;";
  /** Functional interfaces whose single abstract method receives the string to intern. */
  private static final String FUNCTION_INTERFACE = "java/util/function/Function";

  private static final String[] SKIP_PREFIXES = {
    "java/",
    "javax/",
    "jdk/",
    "sun/",
    "com/sun/",
    "net/bytebuddy/",
    "org/mockito/",
    "org/junit/",
    "org/opentest4j/",
    "com/github/cc11001100/weavergirl/"
  };

  @Override
  public byte[] transform(
      ClassLoader loader,
      String className,
      Class<?> classBeingRedefined,
      ProtectionDomain protectionDomain,
      byte[] classfileBuffer) {
    if (classfileBuffer == null || className == null) {
      return null;
    }
    // Classes below the application (boot/platform) are not where untrusted input is concatenated,
    // and their loaders cannot resolve the helper reliably.
    if (loader == null || shouldSkip(className)) {
      return null;
    }
    // A lambda body is irrelevant: the shape being rewritten lives in the enclosing class's
    // bootstrap table (a method-reference handle), so only that class needs a visit.
    if (className.contains("$$Lambda")) {
      return null;
    }
    boolean hasConcat = indexOf(classfileBuffer, CONCAT_MARKER) >= 0;
    boolean hasIntern = indexOf(classfileBuffer, INTERN_MARKER) >= 0;
    boolean hasArrayCopy = indexOf(classfileBuffer, ARRAYCOPY_MARKER) >= 0;
    if (indexOf(classfileBuffer, HELPER_MARKER) >= 0
        || (!hasConcat && !hasIntern && !hasArrayCopy)) {
      return null;
    }
    try {
      return rewrite(classfileBuffer, hasConcat);
    } catch (Throwable ignored) {
      // A class that fails to rewrite must still load untouched; the rest of the agent works.
      return null;
    }
  }

  private static boolean shouldSkip(String className) {
    for (String prefix : SKIP_PREFIXES) {
      if (className.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  private static byte[] rewrite(byte[] classfileBuffer, boolean concat) {
    ClassReader reader = new ClassReader(classfileBuffer);
    Map<String, Integer> maxLocals = readMaxLocals(reader);
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    ConcatClassVisitor visitor = new ConcatClassVisitor(writer, maxLocals, concat);
    reader.accept(visitor, 0);
    // A class whose constant pool merely mentions makeConcat (a log message, a test name) has no
    // call site; rewriting it would only re-serialise identical bytes.
    return visitor.changed ? writer.toByteArray() : null;
  }

  /** {@code maxLocals} is only known at {@code visitMaxs}, so the rewrite needs a first pass. */
  private static Map<String, Integer> readMaxLocals(ClassReader reader) {
    final Map<String, Integer> maxLocals = new HashMap<String, Integer>();
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          @Override
          public MethodVisitor visitMethod(
              int access, String name, String descriptor, String signature, String[] exceptions) {
            final String key = name + descriptor;
            return new MethodVisitor(Opcodes.ASM9) {
              @Override
              public void visitMaxs(int maxStack, int locals) {
                maxLocals.put(key, Integer.valueOf(locals));
              }
            };
          }
        },
        ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    return maxLocals;
  }

  private static final class ConcatClassVisitor extends ClassVisitor {
    private final Map<String, Integer> maxLocals;
    private final boolean concat;
    boolean changed;

    ConcatClassVisitor(ClassVisitor delegate, Map<String, Integer> maxLocals, boolean concat) {
      super(Opcodes.ASM9, delegate);
      this.maxLocals = maxLocals;
      this.concat = concat;
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
      if (delegate == null) {
        return null;
      }
      MethodVisitor intern = new InternCallVisitor(delegate, this);
      Integer locals = maxLocals.get(name + descriptor);
      if (locals == null) {
        return intern;
      }
      // The array-copy rewrite needs the method's own local count; it is the same first pass the
      // concat rewrite reads, so both sit on one visitor chain.
      MethodVisitor arrayCopy = new ArrayCopyCallVisitor(intern, this, locals.intValue());
      return new ConcatMethodVisitor(this, arrayCopy, locals.intValue());
    }
  }

  /**
   * {@code str.intern()} at an application call site: the method is native, so no advice runs
   * inside it. Stack before the call is {@code [receiver]}; the receiver is duplicated, the
   * original call runs on one copy, and the helper records the returned canonical instance's
   * origin and hands it straight back, so the stack ends with exactly the value the call produced.
   * An {@code ldc} of an interned constant is a pool reference, not a call site, and is untouched.
   */
  private static final class InternCallVisitor extends MethodVisitor {
    private final ConcatClassVisitor owner;

    InternCallVisitor(MethodVisitor delegate, ConcatClassVisitor owner) {
      super(Opcodes.ASM9, delegate);
      this.owner = owner;
    }

    @Override
    public void visitMethodInsn(
        int opcode, String ownerName, String name, String descriptor, boolean isInterface) {
      if (opcode == Opcodes.INVOKEVIRTUAL
          && STRING.equals(ownerName)
          && INTERN.equals(name)
          && "()Ljava/lang/String;".equals(descriptor)) {
        super.visitInsn(Opcodes.DUP);
        super.visitMethodInsn(opcode, ownerName, name, descriptor, isInterface);
        super.visitMethodInsn(
            Opcodes.INVOKESTATIC, HELPER, INTERN_RESULT, INTERN_DESCRIPTOR, false);
        this.owner.changed = true;
        return;
      }
      super.visitMethodInsn(opcode, ownerName, name, descriptor, isInterface);
    }
  }

  /**
   * Rewrites {@code System.arraycopy(src, srcPos, dest, destPos, length)} at the call site.
   *
   * <p>Before the call the five operands are on the stack, bottom to top: {@code src, srcPos,
   * dest, destPos, length}. Spilling them into fresh locals (chosen past the method's own
   * {@code maxLocals}) lets the original call run unchanged, then reloads the (dest, src, srcPos,
   * srcPos+length) the helper needs. The inserted code is straight-line and adds no branch target,
   * so the reader's stack map frames stay valid; {@link ClassWriter#COMPUTE_MAXS} recomputes the
   * stack.
   */
  private static final class ArrayCopyCallVisitor extends MethodVisitor {
    private final ConcatClassVisitor owner;
    private final int firstFreeLocal;

    ArrayCopyCallVisitor(MethodVisitor delegate, ConcatClassVisitor owner, int firstFreeLocal) {
      super(Opcodes.ASM9, delegate);
      this.owner = owner;
      this.firstFreeLocal = firstFreeLocal;
    }

    @Override
    public void visitMethodInsn(
        int opcode, String ownerName, String name, String descriptor, boolean isInterface) {
      if (!(opcode == Opcodes.INVOKESTATIC
          && SYSTEM.equals(ownerName)
          && ARRAYCOPY.equals(name)
          && ARRAYCOPY_DESCRIPTOR.equals(descriptor))) {
        super.visitMethodInsn(opcode, ownerName, name, descriptor, isInterface);
        return;
      }
      int srcSlot = firstFreeLocal;      // Object
      int srcPosSlot = srcSlot + 1;      // int
      int destSlot = srcSlot + 2;        // Object
      int destPosSlot = srcSlot + 3;     // int
      int lengthSlot = srcSlot + 4;      // int
      // Stack is [src, srcPos, dest, destPos, length]; spill from the top down.
      super.visitVarInsn(Opcodes.ISTORE, lengthSlot);
      super.visitVarInsn(Opcodes.ISTORE, destPosSlot);
      super.visitVarInsn(Opcodes.ASTORE, destSlot);
      super.visitVarInsn(Opcodes.ISTORE, srcPosSlot);
      super.visitVarInsn(Opcodes.ASTORE, srcSlot);
      super.visitVarInsn(Opcodes.ALOAD, srcSlot);
      super.visitVarInsn(Opcodes.ILOAD, srcPosSlot);
      super.visitVarInsn(Opcodes.ALOAD, destSlot);
      super.visitVarInsn(Opcodes.ILOAD, destPosSlot);
      super.visitVarInsn(Opcodes.ILOAD, lengthSlot);
      super.visitMethodInsn(opcode, ownerName, name, descriptor, isInterface);
      // propagateArrayCopyCall(dest, src, from, to) with the copied window only.
      super.visitVarInsn(Opcodes.ALOAD, destSlot);
      super.visitVarInsn(Opcodes.ALOAD, srcSlot);
      super.visitVarInsn(Opcodes.ILOAD, srcPosSlot);
      super.visitVarInsn(Opcodes.ILOAD, srcPosSlot);
      super.visitVarInsn(Opcodes.ILOAD, lengthSlot);
      super.visitInsn(Opcodes.IADD);
      super.visitMethodInsn(
          Opcodes.INVOKESTATIC, HELPER, ARRAYCOPY_RESULT, ARRAYCOPY_RESULT_DESCRIPTOR, false);
      this.owner.changed = true;
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
      super.visitMaxs(maxStack + 6, Math.max(maxLocals, firstFreeLocal + 5));
    }
  }

  private static final class ConcatMethodVisitor extends MethodVisitor {
    private final ConcatClassVisitor owner;
    private final int firstFreeLocal;

    ConcatMethodVisitor(
        ConcatClassVisitor owner, MethodVisitor delegate, int firstFreeLocal) {
      super(Opcodes.ASM9, delegate);
      this.owner = owner;
      this.firstFreeLocal = firstFreeLocal;
    }

    @Override
    public void visitInvokeDynamicInsn(
        String name, String descriptor, Handle bootstrap, Object... bootstrapArgs) {
      // A method reference inside a lambda metafactory call site (String::intern) is a
      // MethodHandle argument, not a method instruction, so the earlier rewrite never sees it.
      // The handle is pointed at the helper, whose SAM shape (String)String matches exactly.
      if (isMetafactory(bootstrap)) {
        Object[] rewritten = bootstrapArgs.clone();
        boolean changedHere = false;
        for (int i = 0; i < rewritten.length; i++) {
          if (rewritten[i] instanceof Handle && isInternHandle((Handle) rewritten[i])) {
            rewritten[i] = internHelperHandle();
            changedHere = true;
          }
        }
        if (changedHere) {
          owner.changed = true;
          super.visitInvokeDynamicInsn(name, descriptor, bootstrap, rewritten);
          return;
        }
      }
      String recipe = concatRecipe(name, descriptor, bootstrap, bootstrapArgs);
      if (recipe == null) {
        super.visitInvokeDynamicInsn(name, descriptor, bootstrap, bootstrapArgs);
        return;
      }
      owner.changed = true;
      Type[] arguments = Type.getArgumentTypes(descriptor);
      int local = firstFreeLocal;
      int[] slots = new int[arguments.length];
      // The stack holds the arguments bottom to top, so the last one is stored first. Storing pops
      // the operand, which keeps the stack clean for the next one; they are reloaded for the indy.
      for (int i = arguments.length - 1; i >= 0; i--) {
        Type argument = arguments[i];
        slots[i] = local;
        local += argument.getSize();
        super.visitVarInsn(argument.getOpcode(Opcodes.ISTORE), slots[i]);
      }
      for (int i = 0; i < arguments.length; i++) {
        super.visitVarInsn(arguments[i].getOpcode(Opcodes.ILOAD), slots[i]);
      }
      super.visitInvokeDynamicInsn(name, descriptor, bootstrap, bootstrapArgs);
      super.visitLdcInsn(recipe);
      pushInt(arguments.length);
      super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
      for (int i = 0; i < arguments.length; i++) {
        Type argument = arguments[i];
        super.visitInsn(Opcodes.DUP);
        pushInt(i);
        super.visitVarInsn(argument.getOpcode(Opcodes.ILOAD), slots[i]);
        if (argument.getSort() != Type.OBJECT && argument.getSort() != Type.ARRAY) {
          super.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              boxOwner(argument),
              "valueOf",
              "(" + argument.getDescriptor() + ")L" + boxOwner(argument) + ";",
              false);
        }
        super.visitInsn(Opcodes.AASTORE);
      }
      super.visitMethodInsn(
          Opcodes.INVOKESTATIC, HELPER, HELPER_METHOD, HELPER_DESCRIPTOR, false);
    }

    private static boolean isMetafactory(Handle bootstrap) {
      return bootstrap != null
          && "java/lang/invoke/LambdaMetafactory".equals(bootstrap.getOwner());
    }

    private static boolean isInternHandle(Handle handle) {
      return STRING.equals(handle.getOwner())
          && INTERN.equals(handle.getName())
          && "()Ljava/lang/String;".equals(handle.getDesc());
    }

    private static Handle internHelperHandle() {
      return new Handle(
          Opcodes.H_INVOKESTATIC, HELPER, INTERN_METHOD_REF, INTERN_METHOD_REF_DESCRIPTOR, false);
    }

    /** Returns the resolved template, or null when this call site is not a string concat. */
    private static String concatRecipe(
        String name, String descriptor, Handle bootstrap, Object[] bootstrapArgs) {
      if (bootstrap == null || !CONCAT_FACTORY.equals(bootstrap.getOwner())) {
        return null;
      }
      if (MAKE_CONCAT.equals(name)) {
        // No recipe argument: every dynamic argument is concatenated back to back.
        StringBuilder template = new StringBuilder();
        Type[] arguments = Type.getArgumentTypes(descriptor);
        for (int i = 0; i < arguments.length; i++) {
          template.append('\u0001');
        }
        return template.toString();
      }
      if (!MAKE_CONCAT_WITH_CONSTANTS.equals(name)
          || bootstrapArgs.length == 0
          || !(bootstrapArgs[0] instanceof String)) {
        return null;
      }
      return resolveRecipe((String) bootstrapArgs[0], bootstrapArgs);
    }

    private static String resolveRecipe(String recipe, Object[] bootstrapArgs) {
      StringBuilder resolved = new StringBuilder(recipe.length());
      int constant = 1;
      for (int i = 0; i < recipe.length(); i++) {
        char current = recipe.charAt(i);
        if (current == '\u0002') {
          Object value = constant < bootstrapArgs.length ? bootstrapArgs[constant] : null;
          resolved.append(String.valueOf(value));
          constant++;
        } else {
          resolved.append(current);
        }
      }
      return resolved.toString();
    }

    private static String boxOwner(Type argument) {
      switch (argument.getSort()) {
        case Type.BOOLEAN:
          return "java/lang/Boolean";
        case Type.CHAR:
          return "java/lang/Character";
        case Type.BYTE:
          return "java/lang/Byte";
        case Type.SHORT:
          return "java/lang/Short";
        case Type.INT:
          return "java/lang/Integer";
        case Type.LONG:
          return "java/lang/Long";
        case Type.FLOAT:
          return "java/lang/Float";
        case Type.DOUBLE:
          return "java/lang/Double";
        default:
          throw new IllegalArgumentException("not a primitive: " + argument);
      }
    }

    private void pushInt(int value) {
      if (value >= -1 && value <= 5) {
        super.visitInsn(Opcodes.ICONST_0 + value);
      } else if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
        super.visitIntInsn(Opcodes.BIPUSH, value);
      } else if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) {
        super.visitIntInsn(Opcodes.SIPUSH, value);
      } else {
        super.visitLdcInsn(Integer.valueOf(value));
      }
    }
  }

  private static byte[] ascii(String text) {
    byte[] bytes = new byte[text.length()];
    for (int i = 0; i < text.length(); i++) {
      bytes[i] = (byte) text.charAt(i);
    }
    return bytes;
  }

  private static int indexOf(byte[] haystack, byte[] needle) {
    int last = haystack.length - needle.length;
    outer:
    for (int i = 0; i <= last; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  private TaintConcatTransformer() {}
}
