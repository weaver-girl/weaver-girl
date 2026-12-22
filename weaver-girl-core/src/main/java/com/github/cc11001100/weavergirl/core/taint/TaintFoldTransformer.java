package com.github.cc11001100.weavergirl.core.taint;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;

/**
 * Hooks the JDK "fold" methods that the ByteBuddy AgentBuilder path cannot re-define reliably on
 * Java 21 — {@code java.util.Base64$Decoder}/{@code $Encoder} and {@code java.util.Arrays}. It is a
 * raw {@link ClassFileTransformer}: {@code addTransformer + retransformClasses}, then an ASM rewrite
 * that appends one {@code TaintPropagation} call before each {@code ARETURN}.
 *
 * <p>The rewrite only adds straight-line instructions (no new branch targets), so it keeps the
 * reader's stack map frames and lets ASM recompute the max stack. The inserted call's descriptor is
 * the plain method descriptor {@code (args)ret} — the earlier attempt embedded the method name in
 * the descriptor, which ASM read as a field signature and crashed the JVM.
 */
public final class TaintFoldTransformer implements ClassFileTransformer {

  public static final TaintFoldTransformer INSTANCE = new TaintFoldTransformer();

  private static final String PROPAGATION =
      "com/github/cc11001100/weavergirl/api/taint/TaintPropagation";
  /** {@code TaintBridge}, the bootstrap class that owns the cross-thread link table. */
  private static final String PROPAGATION_LINK =
      "com/github/cc11001100/weavergirl/api/taint/TaintBridge";
  /** {@code (Object source, Object target)V} — the plain descriptor, no method name in it. */
  private static final String PROPAGATE = "(Ljava/lang/Object;Ljava/lang/Object;)V";
  /** {@code (Object dest, Object source, int from, int to)V}. */
  private static final String PROPAGATE_ARRAY = "(Ljava/lang/Object;Ljava/lang/Object;II)V";
  /** {@code (CharSequence result, CharSequence source)V}. */
  private static final String SLICE_COPY =
      "(Ljava/lang/CharSequence;Ljava/lang/CharSequence;)V";

  private TaintFoldTransformer() {
  }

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
    try {
      if ("java/util/Base64$Decoder".equals(className)) {
        return rewrite(classfileBuffer, new Base64Hook(false));
      }
      if ("java/util/Base64$Encoder".equals(className)) {
        return rewrite(classfileBuffer, new Base64Hook(true));
      }
      if ("java/util/Arrays".equals(className)) {
        return rewriteArrays(classfileBuffer);
      }
      if ("java/nio/CharBuffer".equals(className)
          || "java/nio/ByteBuffer".equals(className)) {
        return rewriteBufferWrap(classfileBuffer);
      }
      if ("java/io/Reader".equals(className)) {
        return rewriteReaderArray(classfileBuffer);
      }
      if ("java/util/concurrent/CompletableFuture".equals(className)) {
        return rewriteCompletableFuture(classfileBuffer);
      }
      if ("java/io/ObjectOutputStream".equals(className)) {
        return rewriteObjectOutput(classfileBuffer);
      }
      if ("java/io/ObjectInputStream".equals(className)) {
        return rewriteObjectInput(classfileBuffer);
      }
      // The JDK's built-in DOM parser (com.sun.org.apache.xerces.internal): the builder hands the
      // attacker bytes to the parser and getTextContent() reads the text back out. These classes
      // are raw-transformed because the main weave policy excludes com.sun.*, and the builder's
      // parse has no native intrinsic, so the rewrite is safe.
      if ("com/sun/org/apache/xerces/internal/jaxp/DocumentBuilderImpl".equals(className)) {
        return rewriteXercesParse(classfileBuffer);
      }
      if ("com/sun/org/apache/xerces/internal/dom/ParentNode".equals(className)
          || "com/sun/org/apache/xerces/internal/dom/NodeImpl".equals(className)) {
        return rewriteXercesTextContent(classfileBuffer);
      }
      LinkSpec link = linkSpec(className);
      if (link != null) {
        return rewriteLink(classfileBuffer, link);
      }
      return null;
    } catch (Throwable ignored) {
      return null; // a failed rewrite leaves the class untouched
    }
  }

  /**
   * {@code ObjectOutputStream.writeObject(value)}: the stream now holds the value, so a later read
   * back through a stream built on the same bytes can link to it. Woven raw because the stream
   * class is defined before the agent installs, so the builder's advice never runs.
   */
  private static byte[] rewriteObjectOutput(byte[] classfileBuffer) {
    final boolean[] changed = {false};
    ClassReader reader = new ClassReader(classfileBuffer);
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
      @Override
      public MethodVisitor visitMethod(
          int access, String name, String descriptor, String signature, String[] exceptions) {
        MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
        if (("writeObject".equals(name) || "writeUnshared".equals(name))
            && "(Ljava/lang/Object;)V".equals(descriptor)) {
          changed[0] = true;
          // The value is slot 1; setVia(this, value) records the stream -> value link.
          return new LinkArgToThisVisitor(delegate, "propagateSerialized", PROPAGATION);
        }
        return delegate;
      }
    }, 0);
    return changed[0] ? writer.toByteArray() : null;
  }

  /**
   * {@code ObjectInputStream.readObject()}: the value was rebuilt from the stream's bytes, so it
   * inherits the stream's (possibly element/field-aligned) origin.
   */
  private static byte[] rewriteObjectInput(byte[] classfileBuffer) {
    final boolean[] changed = {false};
    ClassReader reader = new ClassReader(classfileBuffer);
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
      @Override
      public MethodVisitor visitMethod(
          int access, String name, String descriptor, String signature, String[] exceptions) {
        MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
        if (("readObject".equals(name) || "readUnshared".equals(name))
            && "()Ljava/lang/Object;".equals(descriptor)) {
          changed[0] = true;
          return new JdkLinkResultVisitor(delegate, "propagateDeserialized");
        }
        return delegate;
      }
    }, 0);
    return changed[0] ? writer.toByteArray() : null;
  }

  /**
   * {@code CompletableFuture}: a completion value is produced on a pool thread and read back on
   * the request thread, so the link has to be cross-thread. {@code thenApply(...)} links the
   * derived stage to its receiver; {@code complete(value)} links the future to the value;
   * {@code get()/join()} hands the future's (possibly cross-thread) origin to the read result.
   * Both sides go through {@code TaintBridge}'s weak cross-thread table.
   */
  private static byte[] rewriteCompletableFuture(byte[] classfileBuffer) {
    final boolean[] changed = {false};
    ClassReader reader = new ClassReader(classfileBuffer);
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
      @Override
      public MethodVisitor visitMethod(
          int access, String name, String descriptor, String signature, String[] exceptions) {
        MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
        // thenApply/thenApplyAsync(fn) -> CompletableFuture: link the result to the receiver (this).
        if (("thenApply".equals(name) || "thenApplyAsync".equals(name))
            && descriptor.startsWith("(Ljava/util/function/Function;")
            && descriptor.endsWith("Ljava/util/concurrent/CompletableFuture;")) {
          changed[0] = true;
          return new LinkThisToResultVisitor(delegate, "setViaShared");
        }
        // complete(value)Z / completeExceptionally: link the future (this) to the value (slot 1).
        if ("complete".equals(name) && "(Ljava/lang/Object;)Z".equals(descriptor)) {
          changed[0] = true;
          return new LinkArgToThisVisitor(delegate, "setViaShared");
        }
        // get()/join(): the returned value inherits the future's origin.
        if ((("get".equals(name) && "()Ljava/lang/Object;".equals(descriptor))
                || ("join".equals(name) && "()Ljava/lang/Object;".equals(descriptor)))
            || ("get".equals(name) && descriptor.startsWith("(J"))) {
          changed[0] = true;
          return new JdkLinkResultVisitor(delegate, "propagateSourceOf");
        }
        return delegate;
      }
    }, 0);
    return changed[0] ? writer.toByteArray() : null;
  }

  /** At ARETURN: {@code setViaShared(this, result)} — the receiver re-exports the new stage. */
  private static final class LinkThisToResultVisitor extends MethodVisitor {
    private final String target;

    LinkThisToResultVisitor(MethodVisitor delegate, String target) {
      super(Opcodes.ASM9, delegate);
      this.target = target;
    }

    @Override
    public void visitInsn(int opcode) {
      if (opcode == Opcodes.ARETURN) {
        // Stack [result]: DUP -> [result, result]; ALOAD 0 -> [result, result, this]; call
        // setViaShared(result, this) (it takes value, carrier), leaves [result].
        super.visitInsn(Opcodes.DUP);
        super.visitVarInsn(Opcodes.ALOAD, 0);
        super.visitMethodInsn(Opcodes.INVOKESTATIC, PROPAGATION_LINK, "setViaShared", PROPAGATE, false);
      }
      super.visitInsn(opcode);
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
      super.visitMaxs(maxStack + 2, maxLocals);
    }
  }

  /** At RETURN: {@code setViaShared(this, arg1)} — the future re-exports the completed value. */
  /**
   * A method that takes a value (slot 1) and links it to {@code this}: {@code METHOD(this, arg1)}.
   * Works for both a {@code RETURN} (void) and a {@code IRETURN} (boolean) tail; the boolean is
   * spilled and reloaded so the return value is unchanged. The target names the
   * {@code TaintBridge}/{@code TaintPropagation} helper the stream/future class calls.
   */
  private static final class LinkArgToThisVisitor extends MethodVisitor {
    private final String target;
    private final String owner;

    LinkArgToThisVisitor(MethodVisitor delegate, String target) {
      this(delegate, target, PROPAGATION_LINK);
    }

    LinkArgToThisVisitor(MethodVisitor delegate, String target, String owner) {
      super(Opcodes.ASM9, delegate);
      this.target = target;
      this.owner = owner;
    }

    @Override
    public void visitInsn(int opcode) {
      if (opcode == Opcodes.IRETURN) {
        super.visitVarInsn(Opcodes.ISTORE, 8);
        super.visitVarInsn(Opcodes.ALOAD, 0); // this
        super.visitVarInsn(Opcodes.ALOAD, 1); // the value
        super.visitMethodInsn(Opcodes.INVOKESTATIC, owner, target, PROPAGATE, false);
        super.visitVarInsn(Opcodes.ILOAD, 8);
      } else if (opcode == Opcodes.RETURN) {
        super.visitVarInsn(Opcodes.ALOAD, 0); // this
        super.visitVarInsn(Opcodes.ALOAD, 1); // the value
        super.visitMethodInsn(Opcodes.INVOKESTATIC, owner, target, PROPAGATE, false);
      }
      super.visitInsn(opcode);
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
      super.visitMaxs(maxStack + 2, Math.max(maxLocals, 9));
    }
  }

  /**
   * {@code DocumentBuilderImpl.parse(InputSource)}: the produced {@code Document} is linked to the
   * input source (via a whole-object link), so the text a later {@code getTextContent()} reads
   * out of it resolves the attacker origin. The builder's parse is a plain method with no native
   * intrinsic; the rewrite is one straight-line link before {@code ARETURN}.
   */
  private static byte[] rewriteXercesParse(byte[] classfileBuffer) {
    final boolean[] changed = {false};
    ClassReader reader = new ClassReader(classfileBuffer);
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
      @Override
      public MethodVisitor visitMethod(
          int access, String name, String descriptor, String signature, String[] exceptions) {
        MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
        if (!"parse".equals(name)
            || !"(Lorg/xml/sax/InputSource;)Lorg/w3c/dom/Document;".equals(descriptor)) {
          return delegate;
        }
        changed[0] = true;
        // The result Document is the ARETURN value; the InputSource is slot 1.
        return new JdkLinkResultVisitor(delegate, "propagateParsed", 1);
      }
    }, 0);
    return changed[0] ? writer.toByteArray() : null;
  }

  /**
   * {@code ParentNode/NodeImpl.getTextContent()} (String): the text node content is the document's
   * attacker text; the read inherits the node's origin (which the parse link put on the whole
   * document/subtree). The String result is the ARETURN value, {@code this} the node.
   */
  private static byte[] rewriteXercesTextContent(byte[] classfileBuffer) {
    final boolean[] changed = {false};
    ClassReader reader = new ClassReader(classfileBuffer);
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
      @Override
      public MethodVisitor visitMethod(
          int access, String name, String descriptor, String signature, String[] exceptions) {
        MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
        if (!"getTextContent".equals(name) || !"()Ljava/lang/String;".equals(descriptor)) {
          return delegate;
        }
        changed[0] = true;
        return new JdkLinkResultVisitor(delegate, "propagateTextOf");
      }
    }, 0);
    return changed[0] ? writer.toByteArray() : null;
  }

  /** A Java method whose ARETURN result inherits a slot: {@code METHOD(result, <slot>)}. */
  private static final class JdkLinkResultVisitor extends MethodVisitor {
    private final String target;
    private final int sourceSlot;

    JdkLinkResultVisitor(MethodVisitor delegate, String target) {
      this(delegate, target, 0);
    }

    JdkLinkResultVisitor(MethodVisitor delegate, String target, int sourceSlot) {
      super(Opcodes.ASM9, delegate);
      this.target = target;
      this.sourceSlot = sourceSlot;
    }

    @Override
    public void visitInsn(int opcode) {
      if (opcode == Opcodes.ARETURN) {
        // Stack [result]: DUP -> [result, result]; ALOAD slot -> [result, result, source]; the
        // call consumes the top two and leaves one [result] for ARETURN.
        super.visitInsn(Opcodes.DUP);
        super.visitVarInsn(Opcodes.ALOAD, sourceSlot);
        super.visitMethodInsn(Opcodes.INVOKESTATIC, PROPAGATION, target, PROPAGATE, false);
      }
      super.visitInsn(opcode);
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
      super.visitMaxs(maxStack + 2, maxLocals);
    }
  }

  /**
   * {@code java.io.Reader.read(char[])}: the base-class convenience method (it delegates to
   * {@code read(char[], int, int)}), and the one a {@code readAll}-shaped loop calls directly.
   * Its own body is three straight-line instructions with no native call, so hooking it here is
   * safe — the concrete {@code read(char[],int,int)} implementations are what run the decoder and
   * cannot be rewritten (see the call-site note). Marks the filled array with the reader's origin.
   */
  private static byte[] rewriteReaderArray(byte[] classfileBuffer) {
    ClassReader reader = new ClassReader(classfileBuffer);
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    ReaderArrayVisitor visitor = new ReaderArrayVisitor(writer);
    reader.accept(visitor, 0);
    return visitor.changed ? writer.toByteArray() : null;
  }

  private static final class ReaderArrayVisitor extends ClassVisitor {
    boolean changed;

    ReaderArrayVisitor(ClassVisitor delegate) {
      super(Opcodes.ASM9, delegate);
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
      if ("read".equals(name) && "([C)I".equals(descriptor)) {
        changed = true;
        return new ReadArrayMethodVisitor(delegate);
      }
      return delegate;
    }
  }

  /**
   * {@code CharBuffer.wrap(CharSequence)} / {@code ByteBuffer.wrap(byte[])} are static factory
   * methods; on a JVM that already loaded the NIO class the builder's wrap advice does not run,
   * so they are hooked raw. Before {@code ARETURN} (stack: [buffer]) the rewrite spills the buffer
   * and calls {@code TaintPropagation.propagateBufferOf(buffer, source)} with the factory's own
   * source argument (slot 0 for a static method).
   */
  private static byte[] rewriteBufferWrap(byte[] classfileBuffer) {
    ClassReader reader = new ClassReader(classfileBuffer);
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    WrapVisitor visitor = new WrapVisitor(writer);
    reader.accept(visitor, 0);
    return visitor.changed ? writer.toByteArray() : null;
  }

  private static final class WrapVisitor extends ClassVisitor {
    boolean changed;

    WrapVisitor(ClassVisitor delegate) {
      super(Opcodes.ASM9, delegate);
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
      if (!"wrap".equals(name)) {
        return delegate;
      }
      boolean fromChars = descriptor.startsWith("(Ljava/lang/CharSequence;)")
          || descriptor.startsWith("(Ljava/lang/CharSequence;II)")
          || descriptor.startsWith("([C)");
      boolean fromBytes = descriptor.startsWith("([B");
      boolean toCharBuffer = descriptor.endsWith(")Ljava/nio/CharBuffer;");
      boolean toByteBuffer = descriptor.endsWith(")Ljava/nio/ByteBuffer;");
      boolean hook = (fromChars && toCharBuffer) || (fromBytes && toByteBuffer);
      if (!hook) {
        return delegate;
      }
      changed = true;
      return new WrapMethodVisitor(delegate);
    }
  }

  /** {@code wrap(...)} is static: slot 0 is the source. Stack-only: keeps the result on the stack. */
  private static final class WrapMethodVisitor extends MethodVisitor {
    WrapMethodVisitor(MethodVisitor delegate) {
      super(Opcodes.ASM9, delegate);
    }

    @Override
    public void visitInsn(int opcode) {
      if (opcode == Opcodes.ARETURN) {
        // Stack is [buffer]: DUP → [buffer, buffer]; ALOAD 0 → [buffer, buffer, source]; the call
        // consumes the top two and leaves one [buffer] for ARETURN.
        super.visitInsn(Opcodes.DUP);
        super.visitVarInsn(Opcodes.ALOAD, 0); // source
        super.visitMethodInsn(
            Opcodes.INVOKESTATIC, PROPAGATION, "propagateBufferOf", PROPAGATE, false);
      }
      super.visitInsn(opcode);
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
      super.visitMaxs(maxStack + 2, maxLocals);
    }
  }

  /**
   * The JDK text/buffer classes whose <em>constructor</em> the ByteBuddy AgentBuilder path does not
   * re-define on this profile (the class is already loaded before the agent installs, and the
   * builder's constructor advice never runs; docs/taint-problems/11). These are raw-ASM rewritten
   * instead, the same path {@code Base64}/{@code Arrays} already take: one link call appended
   * before {@code RETURN} in the constructor, no new branch target, stack map frames preserved.
   *
   * <p>Each spec names the constructor descriptors worth hooking and which API method records the
   * link. The argument is always slot 1 (the single "source" the constructor was handed).
   */
  private static LinkSpec linkSpec(String className) {
    if ("java/io/StringReader".equals(className)) {
      return new LinkSpec("propagateReaderOf", "propagateReaderRead", "ReaderOf");
    }
    if ("java/io/InputStreamReader".equals(className)) {
      return new LinkSpec("propagateReaderOf", "propagateReaderRead", "ReaderOf");
    }
    if ("java/io/BufferedReader".equals(className)) {
      return new LinkSpec("propagateReaderOf", "propagateReaderRead", "ReaderOf");
    }
    if ("java/io/OutputStreamWriter".equals(className)) {
      return new LinkSpec("propagateWriterOf", "propagateWriterWrite", "WriterOf");
    }
    if ("java/io/BufferedWriter".equals(className)) {
      return new LinkSpec("propagateWriterOf", "propagateWriterWrite", "WriterOf");
    }
    if ("java/util/Scanner".equals(className)) {
      return new LinkSpec("propagateSourceOf", "propagateSourceOf", "ScannerOf");
    }
    if ("java/io/DataOutputStream".equals(className)) {
      return new LinkSpec("propagateWriterOf", "propagateWriterWrite", "WriterOf");
    }
    if ("java/io/DataInputStream".equals(className)) {
      return new LinkSpec("propagateReaderOf", "propagateReaderRead", "ReaderOf");
    }
    if ("java/io/PipedInputStream".equals(className)) {
      // PipedInputStream(PipedOutputStream, int): the read end re-exports the write end's data.
      return new LinkSpec("propagateStreamOfLink", "propagateReaderRead", "PipeIn");
    }
    if ("org/xml/sax/InputSource".equals(className)) {
      // InputSource(InputStream|Reader|String): the DOM builder's parse source; link it so the
      // parse hook can resolve the attacker text through it.
      return new LinkSpec("propagateReaderOf", "propagateReaderRead", "SourceOf");
    }
    return null;
  }

  /** A raw-ASM link: a constructor (link the source) or a read method (inherit it). */
  private static final class LinkSpec {
    /** The {@code TaintPropagation} method to call on a constructor. */
    final String method;
    /** The {@code TaintPropagation} method to call on a read method, or null. */
    final String readMethod;
    /** A short label kept for diagnostics only. */
    final String label;

    LinkSpec(String method, String readMethod, String label) {
      this.method = method;
      this.readMethod = readMethod;
      this.label = label;
    }

    /**
     * The constructor descriptors to hook, matched by their sole argument type. A constructor of a
     * reader/writer is hooked when its first argument is a source carrier (a
     * {@code CharSequence/Reader/InputStream} for a reader, a {@code Writer/OutputStream/
     * CharSequence} for a writer, a {@code Readable/String} for a scanner).
     */
    boolean matches(String name, String descriptor) {
      if (!"<init>".equals(name)) {
        return matchesRead(name, descriptor);
      }
      if ("ReaderOf".equals(label)) {
        return descriptor.startsWith("(Ljava/lang/String;)")
            || descriptor.startsWith("(Ljava/io/Reader;)")
            || descriptor.startsWith("(Ljava/io/InputStream;)")
            || descriptor.startsWith("(Ljava/io/InputStream;Ljava/lang/String;)")
            || descriptor.startsWith("(Ljava/io/InputStream;Ljava/nio/charset/Charset;)")
            || descriptor.startsWith("(Ljava/io/InputStream;Ljava/nio/charset/CharsetDecoder;)");
      }
      if ("WriterOf".equals(label)) {
        return descriptor.startsWith("(Ljava/io/OutputStream;)")
            || descriptor.startsWith("(Ljava/io/OutputStream;Ljava/lang/String;)")
            || descriptor.startsWith("(Ljava/io/OutputStream;Ljava/nio/charset/Charset;)")
            || descriptor.startsWith("(Ljava/io/OutputStream;Ljava/nio/charset/CharsetEncoder;)")
            || descriptor.startsWith("(Ljava/io/Writer;)");
      }
      if ("ScannerOf".equals(label)) {
        return descriptor.startsWith("(Ljava/lang/String;)")
            || descriptor.startsWith("(Ljava/lang/Readable;)")
            || descriptor.startsWith("(Ljava/io/InputStream;)");
      }
      if ("SourceOf".equals(label)) {
        return descriptor.startsWith("(Ljava/io/InputStream;)")
            || descriptor.startsWith("(Ljava/io/Reader;)")
            || descriptor.startsWith("(Ljava/lang/String;)");
      }
      if ("PipeIn".equals(label)) {
        // PipedInputStream(PipedOutputStream) / (PipedOutputStream, int): the read end re-exports
        // the write end, and the pair is connected by this constructor.
        return descriptor.startsWith("(Ljava/io/PipedOutputStream;");
      }
      return false;
    }

    /** Read methods whose result inherits the reader/writer source: {@code readLine()}, etc. */
    boolean matchesRead(String name, String descriptor) {
      if (readMethod == null) {
        return false;
      }
      if ("propagateReaderRead".equals(readMethod)) {
        // A String result (readLine/read) inherits the receiver's origin.
        if (("readLine".equals(name) && "()Ljava/lang/String;".equals(descriptor))
            || ("read".equals(name) && "()Ljava/lang/String;".equals(descriptor))
            // DataInputStream.readUTF(): the decoded text is the stream's content.
            || ("readUTF".equals(name) && "()Ljava/lang/String;".equals(descriptor))) {
          return true;
        }
        // A caller-owned char[]/byte[] filled by read(...) is not raw-hooked (see the dispatch
        // note); only the String-returning reads are.
        return false;
      }
      if ("propagateWriterWrite".equals(readMethod)) {
        // The text written is attacker data; the writer's carrier (a ByteArrayOutputStream) has
        // to receive it. The value is slot 1 for the write(String|char[], int, int) forms.
        return ("write".equals(name)
                && ("(Ljava/lang/String;II)V".equals(descriptor)
                    || "([CII)V".equals(descriptor)
                    || "(Ljava/lang/String;)V".equals(descriptor)
                    || "([C)V".equals(descriptor)))
            // DataOutputStream.writeUTF(String): the UTF bytes land in the wrapped stream.
            || ("writeUTF".equals(name) && "(Ljava/lang/String;)V".equals(descriptor));
      }
      // Scanner: the token methods are already woven by AgentBuilder (a top-level class), so the
      // raw path only needs the constructor link; no read half here.
      return false;
    }
  }

  private static byte[] rewriteLink(byte[] classfileBuffer, LinkSpec spec) {
    ClassReader reader = new ClassReader(classfileBuffer);
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    LinkVisitor visitor = new LinkVisitor(writer, spec);
    reader.accept(visitor, 0);
    return visitor.changed ? writer.toByteArray() : null;
  }

  private static final class LinkVisitor extends ClassVisitor {
    private final LinkSpec spec;
    boolean changed;

    LinkVisitor(ClassVisitor delegate, LinkSpec spec) {
      super(Opcodes.ASM9, delegate);
      this.spec = spec;
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
      if (!spec.matches(name, descriptor)) {
        return delegate;
      }
      changed = true;
      if ("<init>".equals(name)) {
        return new LinkMethodVisitor(delegate, spec.method);
      }
      // read(char[]/byte[]) fills the caller's array and returns an int count; its shape differs
      // from a String-returning read, so it gets its own visitor. The rest go through LinkMethodVisitor.
      // read(char[], ...)/read(byte[], ...) are NOT raw-hooked: InputStreamReader's read runs
      // through StreamDecoder and FileChannel natives, and rewriting it made C1 miscompile a
      // native-intrinsic call and crash the JVM (measured SIGSEGV in seek0). The constructor link
      // plus readLine is enough for the line-reader chain.
      boolean arrayRead = false;
      if (arrayRead) {
        return new ReadArrayMethodVisitor(delegate);
      }
      if ("propagateWriterWrite".equals(spec.readMethod)) {
        return new WriteMethodVisitor(delegate);
      }
      return new LinkMethodVisitor(delegate, spec.readMethod);
    }
  }

  /**
   * {@code Writer.write(String|char[], ...)}: the text is attacker data and the carrier the writer
   * was built over (a ByteArrayOutputStream) must receive it. Before {@code RETURN}, calls
   * {@code propagateWriterWrite(this, value)} with the value in slot 1.
   */
  private static final class WriteMethodVisitor extends MethodVisitor {
    WriteMethodVisitor(MethodVisitor delegate) {
      super(Opcodes.ASM9, delegate);
    }

    @Override
    public void visitInsn(int opcode) {
      if (opcode == Opcodes.RETURN) {
        super.visitVarInsn(Opcodes.ALOAD, 0); // this (the writer)
        super.visitVarInsn(Opcodes.ALOAD, 1); // the text written
        super.visitMethodInsn(Opcodes.INVOKESTATIC, PROPAGATION, "propagateWriterWrite",
            PROPAGATE, false);
      }
      super.visitInsn(opcode);
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
      super.visitMaxs(maxStack + 2, maxLocals);
    }
  }

  /**
   * {@code Reader.read(char[], ...)} / {@code InputStream.read(byte[], ...)}: the array in slot 1
   * is filled and an int count is returned. Before {@code IRETURN} (stack: [count]) the rewrite
   * spills the count, marks the array with the receiver's origin, and reloads the count.
   */
  private static final class ReadArrayMethodVisitor extends MethodVisitor {
    private static final int TMP = 8;

    ReadArrayMethodVisitor(MethodVisitor delegate) {
      super(Opcodes.ASM9, delegate);
    }

    @Override
    public void visitInsn(int opcode) {
      if (opcode == Opcodes.IRETURN) {
        super.visitVarInsn(Opcodes.ISTORE, TMP); // tmp = count
        super.visitVarInsn(Opcodes.ALOAD, 1);    // the array
        super.visitVarInsn(Opcodes.ALOAD, 0);    // this (the reader/stream)
        super.visitMethodInsn(Opcodes.INVOKESTATIC, PROPAGATION, "propagateReaderRead",
            PROPAGATE, false);
        super.visitVarInsn(Opcodes.ILOAD, TMP);  // count
      }
      super.visitInsn(opcode);
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
      super.visitMaxs(maxStack + 3, Math.max(maxLocals, TMP + 1));
    }
  }

  /**
   * In the constructor, before {@code RETURN} (no operand on the stack), emits
   * {@code TaintPropagation.<method>(this, arg1)}. {@code this} is slot 0, the source is slot 1.
   * A free local above the constructor's own locals holds nothing across the call (both operands are
   * reloaded), so no stack-map frame is needed and {@code COMPUTE_MAXS} covers the stack depth.
   */
  private static final class LinkMethodVisitor extends MethodVisitor {
    private final String target;

    LinkMethodVisitor(MethodVisitor delegate, String target) {
      super(Opcodes.ASM9, delegate);
      this.target = target;
    }

    @Override
    public void visitInsn(int opcode) {
      if (opcode == Opcodes.RETURN) {
        // constructor: METHOD(this, arg1) records the link (stack is empty here)
        super.visitVarInsn(Opcodes.ALOAD, 0); // this
        super.visitVarInsn(Opcodes.ALOAD, 1); // the source argument
        super.visitMethodInsn(Opcodes.INVOKESTATIC, PROPAGATION, target, PROPAGATE, false);
      } else if (opcode == Opcodes.ARETURN) {
        // read method: METHOD(result, this) leaves the result on the stack. Stack is [result]:
        // DUP → [result, result]; ALOAD 0 → [result, result, this]; the call consumes the top
        // two and leaves one [result], which ARETURN returns. No scratch local is needed, so a
        // method's own locals (readLine uses several) are never clobbered.
        super.visitInsn(Opcodes.DUP);
        super.visitVarInsn(Opcodes.ALOAD, 0); // this
        super.visitMethodInsn(Opcodes.INVOKESTATIC, PROPAGATION, target, PROPAGATE, false);
      }
      super.visitInsn(opcode);
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
      super.visitMaxs(maxStack + 2, maxLocals);
    }
  }

  private static byte[] rewrite(byte[] classfileBuffer, Hook hook) {
    ClassReader reader = new ClassReader(classfileBuffer);
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    FoldVisitor visitor = new FoldVisitor(writer, hook);
    reader.accept(visitor, 0);
    return visitor.changed ? writer.toByteArray() : null;
  }

  /** Which methods to rewrite and how (the descriptor decides the insert shape). */
  private interface Hook {
    /** Whether this method is a fold point; true = rewrite. */
    boolean matches(String name, String descriptor);
  }

  private static final class Base64Hook implements Hook {
    private final boolean encoder;

    Base64Hook(boolean encoder) {
      this.encoder = encoder;
    }

    @Override
    public boolean matches(String name, String descriptor) {
      if (encoder) {
        // encodeToString(byte[])String and encode(byte[])byte[]
        return ("encodeToString".equals(name) && "([B)Ljava/lang/String;".equals(descriptor))
            || ("encode".equals(name) && "([B)[B".equals(descriptor));
      }
      // decode(String)byte[]
      return "decode".equals(name) && "(Ljava/lang/String;)[B".equals(descriptor);
    }
  }

  private static byte[] rewriteArrays(byte[] classfileBuffer) {
    ClassReader reader = new ClassReader(classfileBuffer);
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    ArraysVisitor visitor = new ArraysVisitor(writer);
    reader.accept(visitor, 0);
    return visitor.changed ? writer.toByteArray() : null;
  }

  /** {@code Arrays.copyOf(char[],int)} / {@code copyOfRange(char[],from,to)} are static. */
  private static final class ArraysVisitor extends ClassVisitor {
    boolean changed;

    ArraysVisitor(ClassVisitor delegate) {
      super(Opcodes.ASM9, delegate);
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String desc, String sig, String[] exc) {
      MethodVisitor d = super.visitMethod(access, name, desc, sig, exc);
      if ("copyOf".equals(name) && "([CI)[C".equals(desc)) {
        changed = true;
        return new ArrayCopyMethodVisitor(d, /*range*/ false);
      }
      if ("copyOfRange".equals(name) && "([CII)[C".equals(desc)) {
        changed = true;
        return new ArrayCopyMethodVisitor(d, /*range*/ true);
      }
      // byte[] copyOf/copyOfRange: the bytes are attacker data when the source array is, and a
      // byte[] round trip through new String(bytes, charset) otherwise ends the flow.
      if ("copyOf".equals(name) && "([BI)[B".equals(desc)) {
        changed = true;
        return new ArrayCopyMethodVisitor(d, /*range*/ false);
      }
      if ("copyOfRange".equals(name) && "([BII)[B".equals(desc)) {
        changed = true;
        return new ArrayCopyMethodVisitor(d, /*range*/ true);
      }
      return d;
    }
  }

  /**
   * {@code ARETURN} stack is [result]. Static method: slot 0 = source char[], then from/to.
   * Emits {@code propagateArrayCopy(result, source, from, to)} and returns the result.
   */
  private static final class ArrayCopyMethodVisitor extends MethodVisitor {
    private static final int TMP = 8;
    private final boolean range;

    ArrayCopyMethodVisitor(MethodVisitor delegate, boolean range) {
      super(Opcodes.ASM9, delegate);
      this.range = range;
    }

    @Override
    public void visitInsn(int opcode) {
      if (opcode == Opcodes.ARETURN) {
        super.visitVarInsn(Opcodes.ASTORE, TMP); // tmp = result
        super.visitVarInsn(Opcodes.ALOAD, TMP);  // dest
        super.visitVarInsn(Opcodes.ALOAD, 0);    // source
        if (range) {
          super.visitVarInsn(Opcodes.ILOAD, 1);  // from
          super.visitVarInsn(Opcodes.ILOAD, 2);  // to
        } else {
          super.visitInsn(Opcodes.ICONST_0);     // from = 0
          super.visitVarInsn(Opcodes.ALOAD, 0);
          super.visitInsn(Opcodes.ARRAYLENGTH);  // to = source.length
        }
        super.visitMethodInsn(
            Opcodes.INVOKESTATIC, PROPAGATION, "propagateArrayCopy", PROPAGATE_ARRAY, false);
        super.visitVarInsn(Opcodes.ALOAD, TMP);  // result
      }
      super.visitInsn(opcode);
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
      super.visitMaxs(maxStack + 4, Math.max(maxLocals, TMP + 1));
    }
  }

  private static final class FoldVisitor extends ClassVisitor {
    private final Hook hook;
    boolean changed;

    FoldVisitor(ClassVisitor delegate, Hook hook) {
      super(Opcodes.ASM9, delegate);
      this.hook = hook;
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
      if (hook.matches(name, descriptor)) {
        changed = true;
        return new FoldMethodVisitor(delegate, /*arrayCopy*/ false);
      }
      return delegate;
    }
  }

  /**
   * At each {@code ARETURN} (stack: [result]) emits
   * {@code TaintPropagation.propagate(arg, result)} (instance method: slot 1 is the argument), then
   * reloads the result to return. A free local slot (fixed at 8, above the locals these JDK methods
   * use) holds the result across the call; the max locals is raised to cover it.
   */
  private static final class FoldMethodVisitor extends MethodVisitor {
    private static final int TMP = 8;
    private final boolean arrayCopy;

    FoldMethodVisitor(MethodVisitor delegate, boolean arrayCopy) {
      super(Opcodes.ASM9, delegate);
      this.arrayCopy = arrayCopy;
    }

    @Override
    public void visitInsn(int opcode) {
      if (opcode == Opcodes.ARETURN) {
        super.visitVarInsn(Opcodes.ASTORE, TMP); // tmp = result
        super.visitVarInsn(Opcodes.ALOAD, 1);    // arg (instance method slot 1)
        super.visitVarInsn(Opcodes.ALOAD, TMP);  // [arg, result]
        super.visitMethodInsn(Opcodes.INVOKESTATIC, PROPAGATION, "propagate", PROPAGATE, false);
        super.visitVarInsn(Opcodes.ALOAD, TMP);  // [result]
      }
      super.visitInsn(opcode);
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
      super.visitMaxs(maxStack + 3, Math.max(maxLocals, TMP + 1));
    }
  }

  /** {@code StringBuilder(String)} / {@code (CharSequence)} ctor: exact slice copy from the arg. */
  private static byte[] rewriteBuilder(byte[] classfileBuffer) {
    ClassReader reader = new ClassReader(classfileBuffer);
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    BuilderVisitor visitor = new BuilderVisitor(writer);
    reader.accept(visitor, 0);
    return visitor.changed ? writer.toByteArray() : null;
  }

  private static final class BuilderVisitor extends ClassVisitor {
    boolean changed;

    BuilderVisitor(ClassVisitor d) {
      super(Opcodes.ASM9, d);
    }

    @Override
    public MethodVisitor visitMethod(
        int acc, String name, String desc, String sig, String[] exc) {
      MethodVisitor d = super.visitMethod(acc, name, desc, sig, exc);
      if ("<init>".equals(name)
          && ("(Ljava/lang/String;)V".equals(desc) || "(Ljava/lang/CharSequence;)V".equals(desc))) {
        changed = true;
        return new MethodVisitor(Opcodes.ASM9, d) {
          @Override
          public void visitInsn(int op) {
            if (op == Opcodes.RETURN) {
              super.visitVarInsn(Opcodes.ALOAD, 0); // this
              super.visitVarInsn(Opcodes.ALOAD, 1); // the argument
              super.visitMethodInsn(
                  Opcodes.INVOKESTATIC, PROPAGATION, "propagateSliceCopy", SLICE_COPY, false);
            }
            super.visitInsn(op);
          }

          @Override
          public void visitMaxs(int ms, int ml) {
            super.visitMaxs(ms + 2, ml);
          }
        };
      }
      return d;
    }
  }


}
