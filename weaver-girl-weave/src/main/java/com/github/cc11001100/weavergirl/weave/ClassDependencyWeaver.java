package com.github.cc11001100.weavergirl.weave;

import java.util.LinkedHashSet;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Reports the classes a class file references, read from its header, descriptors and instruction
 * stream.
 *
 * <p>This is the class-level counterpart of the instruction weavers: it emits a report per class
 * rather than per executed instruction, and it needs no weaving at all — the dependency set is in
 * the bytes the JVM is about to define. That makes it the primitive behind "which classes can reach
 * {@code java.lang.Runtime}" without loading an application class, weaving a sink, or executing
 * anything.
 *
 * <p>Every reference form is reported with a short kind:
 *
 * <ul>
 *   <li>{@code "SUPER"} — the superclass and the interfaces in the class header;
 *   <li>{@code "NEW"} — {@code new}/{@code anewarray}/{@code checkcast}/{@code instanceof} targets
 *       and multi-dimensional array descriptors;
 *   <li>{@code "FIELD"} — the owner of a {@code getfield}/{@code putfield} (and the static forms),
 *       plus its type;
 *   <li>{@code "METHOD"} — the owner of an {@code invokevirtual}/{@code invokeinterface}/
 *       {@code invokestatic}/{@code invokespecial}, plus its parameter and return types;
 *   <li>{@code "CONSTANT"} — {@code ldc} of a class/method-type constant, a {@code MethodHandle}'s
 *       owner, a {@code ConstantDynamic}'s bootstrap owner, and an {@code invokedynamic} bootstrap;
 *   <li>{@code "CATCH"} — a catch type (both the throws clause and the exception table);
 *   <li>{@code "SIGNATURE"} — the types named in a field or method descriptor.
 * </ul>
 *
 * <p>Arrays are unwrapped to their element type ({@code [Ljava/lang/String;} reports
 * {@code java/lang/String}; a primitive array reports nothing), and internal names are reported in
 * the slash form the class file uses. Each distinct {@code (kind, owner)} pair is reported once, in
 * class-file order.
 *
 * <p>The report goes to a {@link DependencySink} callback rather than to a woven hook: there is no
 * instruction to attach it to, and adding a synthetic initializer would change the class's shape on
 * the retransform path, which the JVM forbids. The bytes are returned unchanged.
 *
 * @since 1.0.0
 */
public final class ClassDependencyWeaver {

  /** Receives one dependency as it is found. */
  @FunctionalInterface
  public interface DependencySink {
    /**
     * @param self the class being scanned, internal name
     * @param kind the reference kind ({@code SUPER}, {@code NEW}, {@code FIELD}, {@code METHOD},
     *     {@code CONSTANT}, {@code CATCH} or {@code SIGNATURE})
     * @param owner the referenced class's internal name
     */
    void dependency(String self, String kind, String owner);
  }

  /**
   * One class whose references are reported.
   *
   * @param sink the callback for each distinct dependency
   * @param dedupe a key set shared across transforms, so a class visited twice (definition and
   *     retransform) is reported once; null reports on every call
   */
  public static final class Plan {
    private final DependencySink sink;
    private final Set<String> dedupe;

    /**
     * Creates a plan.
     *
     * @param sink the callback
     * @param dedupe the key set to remember reported classes in, or null
     */
    public Plan(DependencySink sink, Set<String> dedupe) {
      this.sink = sink;
      this.dedupe = dedupe;
    }
  }

  private ClassDependencyWeaver() {}

  /**
   * Scans {@code classFile} and reports its references; the bytes are never changed.
   *
   * @param classFile the original bytes
   * @param plan the sink, or null to do nothing
   * @return the same array
   */
  public static byte[] weave(byte[] classFile, Plan plan) {
    if (plan == null || classFile == null) {
      return classFile;
    }
    ClassReader reader = new ClassReader(classFile);
    final String self = reader.getClassName();
    if (plan.dedupe != null && !plan.dedupe.add(self)) {
      return classFile;
    }
    final DependencyCollector collector = new DependencyCollector();
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          @Override
          public void visit(
              int version, int access, String name, String sig, String superName,
              String[] interfaces) {
            collector.add("SUPER", superName);
            if (interfaces != null) {
              for (String itf : interfaces) {
                collector.add("SUPER", itf);
              }
            }
            super.visit(version, access, name, sig, superName, interfaces);
          }

          @Override
          public FieldVisitor visitField(
              int access, String name, String desc, String sig, Object value) {
            collector.addDescriptor("SIGNATURE", desc);
            return super.visitField(access, name, desc, sig, value);
          }

          @Override
          public MethodVisitor visitMethod(
              int access, String name, String desc, String sig, String[] exceptions) {
            collector.addDescriptor("SIGNATURE", desc);
            if (exceptions != null) {
              for (String thrown : exceptions) {
                collector.add("CATCH", thrown);
              }
            }
            return new MethodVisitor(Opcodes.ASM9) {
              @Override
              public void visitTypeInsn(int opcode, String type) {
                collector.addTypeOrDescriptor("NEW", type);
              }

              @Override
              public void visitFieldInsn(int opcode, String owner, String name, String desc) {
                collector.add("FIELD", owner);
                collector.addDescriptor("FIELD", desc);
              }

              @Override
              public void visitMethodInsn(
                  int opcode, String owner, String name, String desc, boolean isInterface) {
                collector.add("METHOD", owner);
                collector.addDescriptor("METHOD", desc);
              }

              @Override
              public void visitInvokeDynamicInsn(
                  String name, String desc, Handle bootstrap, Object... arguments) {
                collector.add("CONSTANT", bootstrap.getOwner());
                collector.addDescriptor("METHOD", desc);
                if (arguments != null) {
                  for (Object argument : arguments) {
                    collector.addArgument(argument);
                  }
                }
              }

              @Override
              public void visitLdcInsn(Object value) {
                if (value instanceof Type) {
                  collector.addDescriptor("CONSTANT", ((Type) value).getDescriptor());
                } else if (value instanceof Handle) {
                  collector.add("CONSTANT", ((Handle) value).getOwner());
                }
                super.visitLdcInsn(value);
              }

              @Override
              public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
                collector.add("CATCH", type);
              }

              @Override
              public void visitMultiANewArrayInsn(String desc, int dimensions) {
                collector.addDescriptor("NEW", desc);
              }
            };
          }
        },
        ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
    for (Dependency dependency : collector.ordered) {
      plan.sink.dependency(self, dependency.kind, dependency.owner);
    }
    return classFile;
  }

  /** A distinct {@code (kind, owner)} reference. */
  private static final class Dependency {
    final String kind;
    final String owner;

    Dependency(String kind, String owner) {
      this.kind = kind;
      this.owner = owner;
    }
  }

  /** Collects distinct dependencies in class-file order. */
  private static final class DependencyCollector {
    final Set<String> seen = new LinkedHashSet<>();
    final java.util.List<Dependency> ordered = new java.util.ArrayList<>();

    void add(String kind, String owner) {
      if (kind == null || owner == null || owner.isEmpty() || owner.startsWith("[")) {
        return;
      }
      if (seen.add(kind + ':' + owner)) {
        ordered.add(new Dependency(kind, owner));
      }
    }

    /** A type instruction names either a plain internal name or an array descriptor. */
    void addTypeOrDescriptor(String kind, String type) {
      if (type.startsWith("[")) {
        addDescriptor(kind, type);
      } else {
        add(kind, type);
      }
    }

    void addDescriptor(String kind, String descriptor) {
      if (descriptor == null || descriptor.isEmpty()) {
        return;
      }
      collect(kind, Type.getType(descriptor));
    }

    private void collect(String kind, Type type) {
      int sort = type.getSort();
      if (sort == Type.ARRAY) {
        collect(kind, type.getElementType());
        return;
      }
      if (sort == Type.OBJECT) {
        add(kind, type.getInternalName());
        return;
      }
      if (sort == Type.METHOD) {
        for (Type argument : type.getArgumentTypes()) {
          collect(kind, argument);
        }
        collect(kind, type.getReturnType());
      }
    }

    void addArgument(Object argument) {
      if (argument instanceof Type) {
        addDescriptor("CONSTANT", ((Type) argument).getDescriptor());
      } else if (argument instanceof Handle) {
        add("CONSTANT", ((Handle) argument).getOwner());
      }
    }
  }
}
