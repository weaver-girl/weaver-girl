package com.github.cc11001100.weavergirl.weave;

import java.io.InputStream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Reads facts about a class from its class file, without defining it.
 *
 * <p>Two callers need these facts while the JVM is in the middle of defining a class or before it
 * has been loaded, where {@code Class.forName} is either forbidden ("attempted duplicate class
 * definition") or simply unavailable:
 *
 * <ul>
 *   <li>{@link #commonSuperType} answers the frame-merging question {@code ClassWriter} asks when it
 *       recomputes a method's stack map;
 *   <li>{@link #methodsOf} lists a class's methods with their descriptors and access flags, so a
 *       pointcut's method matcher can be decided on the definition path (a name regex, a return
 *       type, a signature) — the method list a weaving engine needs to decide which methods to
 *       select without loading the type.
 * </ul>
 *
 * <p>Everything here reads a {@code .class} resource from the loader and never initialises or defines
 * it. A class whose resource cannot be read answers an empty result, which is the safe outcome for
 * every caller: an unknown relationship merges to {@code Object}, and an unknown method list
 * selects nothing rather than everything.
 *
 * @since 1.0.0
 */
public final class ClassFileMetadata {

  private ClassFileMetadata() {}

  /**
   * One declared method, as read from a class file.
   *
   * @param name the method name
   * @param descriptor the JVM descriptor
   * @param access the access flags ({@code ACC_STATIC}, {@code ACC_ABSTRACT}, …)
   * @since 1.0.0
   */
  public static final class MethodInfo {
    private final String name;
    private final String descriptor;
    private final int access;
    private final String[] annotations;
    private final java.util.Map<Integer, String[]> parameterAnnotations;

    MethodInfo(
        String name,
        String descriptor,
        int access,
        String[] annotations,
        java.util.Map<Integer, String[]> parameterAnnotations) {
      this.name = name;
      this.descriptor = descriptor;
      this.access = access;
      this.annotations = annotations;
      this.parameterAnnotations = parameterAnnotations;
    }

    /**
     * The method name.
     *
     * @return the name
     */
    public String name() {
      return name;
    }

    /**
     * The method's JVM descriptor.
     *
     * @return the descriptor
     */
    public String descriptor() {
      return descriptor;
    }

    /**
     * The method's access flags.
     *
     * @return the access flags
     */
    public int access() {
      return access;
    }

    /**
     * The dotted names of the annotations on the method itself, read from the class file.
     *
     * <p>This is what lets an {@code ANNOTATION} matcher be decided on the definition path: the
     * annotation's presence is a class-file attribute, so it does not need the loaded type the
     * usual reflective match would require.
     *
     * @return the annotation names; never null, possibly empty
     */
    public String[] annotationNames() {
      return annotations;
    }

    /**
     * The annotations declared on the synthetic {@link SyntheticParameter}-style indexes, by
     * parameter position (from the class file's {@code RuntimeVisibleParameterAnnotations}).
     *
     * @return a best-effort map of parameter index to annotation names; never null
     */
    public java.util.Map<Integer, String[]> parameterAnnotationNames() {
      return parameterAnnotations;
    }

    /**
     * The method's parameter types, as the JVM descriptors the verifier and boxer need.
     *
     * @return the parameter type descriptors, never null
     */
    public org.objectweb.asm.Type[] parameterTypes() {
      return org.objectweb.asm.Type.getArgumentTypes(descriptor);
    }

    /**
     * The method's declared return type.
     *
     * @return the return type
     */
    public org.objectweb.asm.Type returnType() {
      return org.objectweb.asm.Type.getReturnType(descriptor);
    }

    /**
     * The dotted names of the parameter types, matching {@code Class#getName()} for the same type.
     *
     * <p>{@code Class.getName()} spells an array with the JVM descriptor form
     * ({@code [Ljava.lang.String;}), so the same spelling is produced here from the ASM type. A
     * matcher that compares parameter type names therefore matches identically on the definition
     * path and on the loaded path.
     *
     * @return one dotted type name per parameter
     */
    public String[] parameterTypeNames() {
      org.objectweb.asm.Type[] types = parameterTypes();
      String[] names = new String[types.length];
      for (int i = 0; i < types.length; i++) {
        names[i] = classNameOf(types[i]);
      }
      return names;
    }

    private static String classNameOf(org.objectweb.asm.Type type) {
      if (type.getSort() == org.objectweb.asm.Type.ARRAY) {
        return type.getDescriptor().replace('/', '.');
      }
      return type.getClassName();
    }

    @Override
    public String toString() {
      return name + descriptor;
    }
  }

  /**
   * Lists the methods declared by a class, read from its class file.
   *
   * <p>This is the definition-path substitute for {@code Class#getDeclaredMethods}, which needs a
   * loaded class. It reports every method in the class file, including synthetic and bridge
   * methods; a caller that wants only ordinary methods filters on {@link MethodInfo#access()}.
   *
   * @param internalName the class's internal name
   * @param loader the loader to read the class file from, or null for the bootstrap/system loaders
   * @return the declared methods, in class-file order; empty when the resource is not readable
   */
  public static java.util.List<MethodInfo> methodsOf(String internalName, ClassLoader loader) {
    InputStream in = resourceFor(internalName, loader);
    if (in == null) {
      return new java.util.ArrayList<>();
    }
    try {
      return readMethods(in);
    } finally {
      try {
        in.close();
      } catch (java.io.IOException ignored) {
        // best effort
      }
    }
  }

  /**
   * Lists the methods declared by a class from class-file bytes already in hand.
   *
   * <p>The class-file twin of {@link #methodsOf(String, ClassLoader)}, for a caller that is already
   * holding the bytes: the definition path is inside the transform callback, where the bytes handed
   * to it are the only copy guaranteed to be this loader's class. Looking the resource up again is a
   * second class-path read and, for a type defined from a byte array that was never on the class
   * path, finds nothing at all.
   *
   * @param classfileBuffer the class file bytes
   * @return the declared methods, in class-file order; empty when the bytes are unreadable
   * @since 1.2.0
   */
  public static java.util.List<MethodInfo> methodsOf(byte[] classfileBuffer) {
    if (classfileBuffer == null) {
      return new java.util.ArrayList<>();
    }
    try {
      return readMethods(new ClassReader(
              new java.io.ByteArrayInputStream(classfileBuffer)));
    } catch (Throwable unreadable) {
      return new java.util.ArrayList<>();
    }
  }

  /**
   * Reads the method table from an open stream, closing nothing (the caller owns the stream).
   *
   * <p>The single visitor every methodsOf overload shares, so the resource path and the byte-array
   * path report exactly the same table.
   */
  private static java.util.List<MethodInfo> readMethods(InputStream in) {
    try {
      return readMethods(new ClassReader(in));
    } catch (Throwable unreadable) {
      return new java.util.ArrayList<>();
    }
  }

  private static java.util.List<MethodInfo> readMethods(ClassReader reader) {
    java.util.List<MethodInfo> methods = new java.util.ArrayList<>();
    try {
      reader.accept(
          new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                int access, String name, String descriptor, String signature, String[] exceptions) {
              return new MethodVisitor(Opcodes.ASM9) {
                private String[] annotations = EMPTY;
                private java.util.Map<Integer, String[]> parameterAnnotations = EMPTY_PARAMETER_MAP;

                @Override
                public org.objectweb.asm.AnnotationVisitor visitAnnotation(
                    String annotationDescriptor, boolean visible) {
                  annotations =
                      append(annotations, dottedName(annotationDescriptor));
                  return null;
                }

                @Override
                public org.objectweb.asm.AnnotationVisitor visitParameterAnnotation(
                    int parameter, String annotationDescriptor, boolean visible) {
                  parameterAnnotations =
                      appendAt(parameterAnnotations, parameter, dottedName(annotationDescriptor));
                  return null;
                }

                @Override
                public void visitEnd() {
                  methods.add(
                      new MethodInfo(name, descriptor, access, annotations, parameterAnnotations));
                }
              };
            }
          },
          ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    } catch (Throwable unreadable) {
      methods.clear();
    }
    return methods;
  }

  /**
   * Lists the fields declared by a class, read from its class file.
   *
   * <p>The field twin of {@link #methodsOf}: what a field rule needs in order to decide whether it
   * selects a field, without loading the class. The accessor-method path (a getter/setter whose
   * name a field pointcut resolves at dispatch time) is a different question and stays in the
   * transformer; this is the declaration itself.
   *
   * @param internalName the class's internal name
   * @param loader the loader to read the class file from, or null for the bootstrap/system loaders
   * @return the declared fields, in class-file order; empty when the resource is not readable
   * @since 1.1.0
   */
  public static java.util.List<ClassFileFieldInfo> fieldsOf(String internalName, ClassLoader loader) {
    java.util.List<ClassFileFieldInfo> fields = new java.util.ArrayList<>();
    InputStream in = resourceFor(internalName, loader);
    if (in == null) {
      return fields;
    }
    try {
      new ClassReader(in).accept(
          new ClassVisitor(Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.FieldVisitor visitField(
                int access, String name, String descriptor, String signature, Object value) {
              return new org.objectweb.asm.FieldVisitor(Opcodes.ASM9) {
                private String[] annotations = EMPTY;

                @Override
                public org.objectweb.asm.AnnotationVisitor visitAnnotation(
                    String annotationDescriptor, boolean visible) {
                  annotations = append(annotations, dottedName(annotationDescriptor));
                  return null;
                }

                @Override
                public void visitEnd() {
                  fields.add(new ClassFileFieldInfo(name, descriptor, access, annotations));
                }
              };
            }
          },
          ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    } catch (Throwable unreadable) {
      fields.clear();
    } finally {
      try {
        in.close();
      } catch (java.io.IOException ignored) {
        // best effort
      }
    }
    return fields;
  }

  /**
   * The dotted supertype and interface names of a class, read from its class file.
   *
   * <p>What a class-level matcher needs on the definition path: {@code subclassOf} /
   * {@code implementing} can be decided from the header alone (see
   * {@link #isSubtypeOf}), and a diagnostic scan needs the same names to say "this jar's class
   * extends the type your pointcut names". Never defines or loads the class.
   *
   * @param internalName the class's internal name
   * @param loader the loader to read the class file from, or null
   * @return the dotted superclass in slot 0 and every direct interface after it, or null when the
   *     resource is unreadable
   * @since 1.1.0
   */
  public static String[] superTypesOf(String internalName, ClassLoader loader) {
    String[] header = readHeader(internalName, loader);
    if (header == null) {
      return null;
    }
    String[] dotted = new String[header.length];
    for (int i = 0; i < header.length; i++) {
      dotted[i] = header[i] == null ? null : header[i].replace('/', '.');
    }
    return dotted;
  }

  /**
   * Whether a class file's header names {@code typeName} as an ancestor or a direct interface.
   *
   * <p>Walks the hierarchy over class-path resources, never defining a class. An unreadable branch
   * stops there, so the answer can be a false negative and never a false positive.
   *
   * @param internalName the candidate's internal name
   * @param typeName the dotted ancestor name
   * @param loader the loader to read class files from, or null for the bootstrap/system loaders
   * @return true when the ancestor (or the type itself) appears in the hierarchy
   * @since 1.1.0
   */
  public static boolean isSubtypeOf(String internalName, String typeName, ClassLoader loader) {
    if (internalName == null || typeName == null) {
      return false;
    }
    String target = typeName.replace('.', '/');
    if (internalName.equals(target)) {
      return true;
    }
    return ancestors(internalName, loader).contains(target);
  }

  private static final String[] EMPTY = new String[0];
  private static final java.util.Map<Integer, String[]> EMPTY_PARAMETER_MAP =
      java.util.Collections.emptyMap();

  private static String[] append(String[] current, String value) {
    String[] next = new String[current.length + 1];
    System.arraycopy(current, 0, next, 0, current.length);
    next[current.length] = value;
    return next;
  }

  /** Appends a parameter annotation to its position's list, copying the map first. */
  private static java.util.Map<Integer, String[]> appendAt(
      java.util.Map<Integer, String[]> current, int parameter, String value) {
    java.util.Map<Integer, String[]> next =
        new java.util.HashMap<>(java.util.Collections.emptyMap());
    if (current != null && !current.isEmpty()) {
      next.putAll(current);
    }
    String[] existing = next.get(parameter);
    next.put(parameter, append(existing == null ? EMPTY : existing, value));
    return java.util.Collections.unmodifiableMap(next);
  }

  /** Converts a class-file annotation descriptor ({@code Lpkg/Thing;}) to its dotted name. */
  private static String dottedName(String descriptor) {
    if (descriptor == null) {
      return null;
    }
    if (descriptor.length() < 2 || descriptor.charAt(0) != 'L') {
      return descriptor;
    }
    return descriptor.substring(1, descriptor.length() - 1).replace('/', '.');
  }

  /**
   * The common supertype of two internal names, read from the class path rather than loaded.
   *
   * @param typeA the first internal name
   * @param typeB the second internal name
   * @param loader the loader to read class files from, or null for the bootstrap/system loaders
   * @return the common supertype's internal name; never null
   */
  public static String commonSuperType(String typeA, String typeB, ClassLoader loader) {
    if (typeA.equals(typeB)) {
      return typeA;
    }
    // Arrays merge to Object for the verifier: a frame naming Object is wider than the truth but
    // never narrower, which is all the verifier requires. Avoiding the array algebra here keeps
    // the common case cheap and the fallback always safe.
    if (typeA.startsWith("[") || typeB.startsWith("[")) {
      return "java/lang/Object";
    }
    java.util.Set<String> ancestorsOfA = ancestors(typeA, loader);
    java.util.Set<String> ancestorsOfB = ancestors(typeB, loader);
    if (ancestorsOfA.contains(typeB)) {
      // B is a supertype of A.
      return typeB;
    }
    if (ancestorsOfB.contains(typeA)) {
      // A is a supertype of B.
      return typeA;
    }
    String cursor = typeA;
    while (cursor != null) {
      if (ancestorsOfB.contains(cursor)) {
        return cursor;
      }
      if ("java/lang/Object".equals(cursor)) {
        break;
      }
      String[] header = readHeader(cursor, loader);
      cursor = header == null ? null : header[0];
    }
    return "java/lang/Object";
  }

  private static java.util.Set<String> ancestors(String internalName, ClassLoader loader) {
    java.util.Set<String> result = new java.util.HashSet<>();
    java.util.ArrayDeque<String> pending = new java.util.ArrayDeque<>();
    String[] header = readHeader(internalName, loader);
    if (header == null) {
      return result;
    }
    for (String parent : header) {
      if (parent != null && !parent.isEmpty()) {
        pending.add(parent);
      }
    }
    while (!pending.isEmpty()) {
      String current = pending.poll();
      if (!result.add(current)) {
        continue;
      }
      String[] currentHeader = readHeader(current, loader);
      if (currentHeader == null) {
        continue;
      }
      for (String parent : currentHeader) {
        if (parent != null && !parent.isEmpty()) {
          pending.add(parent);
        }
      }
    }
    return result;
  }

  /** Reads a class file's {@code superName, interfaces...} without defining the class. */
  private static String[] readHeader(String internalName, ClassLoader loader) {
    InputStream in = resourceFor(internalName, loader);
    if (in == null) {
      return null;
    }
    try {
      org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(in);
      String superName = reader.getSuperName();
      String[] interfaces = reader.getInterfaces();
      String[] header = new String[1 + (interfaces == null ? 0 : interfaces.length)];
      header[0] = superName;
      if (interfaces != null) {
        System.arraycopy(interfaces, 0, header, 1, interfaces.length);
      }
      return header;
    } catch (Throwable unreadable) {
      return null;
    } finally {
      try {
        in.close();
      } catch (java.io.IOException ignored) {
        // best effort
      }
    }
  }

  /**
   * Opens the class file resource for {@code internalName}, trying the defining loader, then the
   * context loader, then this module's own loader, then the system loader.
   *
   * @param internalName the class's internal name
   * @param loader the preferred loader, or null
   * @return an open stream, or null when no loader sees the resource
   */
  private static InputStream resourceFor(String internalName, ClassLoader loader) {
    String resource = internalName + ".class";
    if (loader != null) {
      InputStream in = loader.getResourceAsStream(resource);
      if (in != null) {
        return in;
      }
    }
    ClassLoader context = Thread.currentThread().getContextClassLoader();
    if (context != null && context != loader) {
      InputStream in = context.getResourceAsStream(resource);
      if (in != null) {
        return in;
      }
    }
    ClassLoader own = ClassFileMetadata.class.getClassLoader();
    if (own != null && own != loader && own != context) {
      InputStream in = own.getResourceAsStream(resource);
      if (in != null) {
        return in;
      }
    }
    return ClassLoader.getSystemResourceAsStream(resource);
  }
}
