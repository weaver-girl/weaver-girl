package com.github.cc11001100.weavergirl.weave;

/**
 * One declared field, as read from a class file without defining the class.
 *
 * <p>The field twin of {@link ClassFileMetadata.MethodInfo}: it carries what a field pointcut needs
 * to decide whether it selects a field — the name, the JVM type descriptor, the access flags and
 * the annotations — so a field rule can be scanned against a jar, or a class about to be defined,
 * without a single class being loaded.
 *
 * @since 1.1.0
 */
public final class ClassFileFieldInfo {

  private final String name;
  private final String descriptor;
  private final int access;
  private final String[] annotations;

  ClassFileFieldInfo(String name, String descriptor, int access, String[] annotations) {
    this.name = name;
    this.descriptor = descriptor;
    this.access = access;
    this.annotations = annotations;
  }

  /**
   * The field name.
   *
   * @return the name
   */
  public String name() {
    return name;
  }

  /**
   * The field's JVM type descriptor ({@code Ljava/lang/String;}, {@code I}, …).
   *
   * @return the descriptor
   */
  public String descriptor() {
    return descriptor;
  }

  /**
   * The field's access flags ({@code ACC_STATIC}, {@code ACC_FINAL}, …).
   *
   * @return the access flags
   */
  public int access() {
    return access;
  }

  /**
   * The dotted names of the annotations declared on the field.
   *
   * @return the annotation names; never null, possibly empty
   */
  public String[] annotationNames() {
    return annotations;
  }

  @Override
  public String toString() {
    return name + ":" + descriptor;
  }
}
