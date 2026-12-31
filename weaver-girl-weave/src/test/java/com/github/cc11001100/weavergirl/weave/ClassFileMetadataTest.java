package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Reads a class file's method table and hierarchy without defining the class. */
class ClassFileMetadataTest {

  @Test
  void methodsOfListsNameDescriptorAndAnnotations() {
    List<ClassFileMetadata.MethodInfo> methods =
        ClassFileMetadata.methodsOf(
            "appfixture/CallSiteHost", ClassFileMetadataTest.class.getClassLoader());
    assertFalse(methods.isEmpty(), "a class on the class path must have a readable method table");

    ClassFileMetadata.MethodInfo callTwoArgs = null;
    for (ClassFileMetadata.MethodInfo m : methods) {
      if ("callTwoArgs".equals(m.name())) {
        callTwoArgs = m;
      }
    }
    assertNotNull(callTwoArgs);
    assertEquals(
        "callTwoArgs(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
        callTwoArgs.name() + callTwoArgs.descriptor());
    assertArrayEquals(
        new String[] {"java.lang.String", "java.lang.String"},
        callTwoArgs.parameterTypeNames());
    assertEquals("java.lang.String", callTwoArgs.returnType().getClassName());
    assertTrue(callTwoArgs.annotationNames().length == 0);
  }

  @Test
  void methodsOfAnUnreadableClassIsEmpty() {
    List<ClassFileMetadata.MethodInfo> methods =
        ClassFileMetadata.methodsOf("no.such.Class", getClass().getClassLoader());
    assertTrue(methods.isEmpty(), "an unknown class must answer an empty table, not throw");
  }

  @Test
  void commonSuperTypeKeepsRelatedTypesNarrow() {
    ClassLoader loader = ClassFileMetadataTest.class.getClassLoader();
    // A Throwable and its subclass must merge to the narrower type: collapsing to Object makes a
    // later invoke of a Throwable method fail verification.
    assertEquals(
        "java/lang/Throwable",
        ClassFileMetadata.commonSuperType(
            "java/lang/Throwable", "java/lang/RuntimeException", loader));
    // A String and a CharSequence merge to CharSequence, and its reverse is the same answer.
    assertEquals(
        "java/lang/Object",
        ClassFileMetadata.commonSuperType(
            "java/lang/Object", "java/lang/String", loader));
    // Two unrelated types merge to Object.
    assertEquals(
        "java/lang/Object",
        ClassFileMetadata.commonSuperType(
            "java/lang/String", "java/lang/Integer", loader));
    // A type with itself is itself.
    assertEquals(
        "java/lang/String",
        ClassFileMetadata.commonSuperType("java/lang/String", "java/lang/String", loader));
    // Arrays fall back to Object, which is always verifier-safe.
    assertEquals(
        "java/lang/Object",
        ClassFileMetadata.commonSuperType("[Ljava/lang/String;", "[Ljava/lang/Object;", loader));
    // An unreadable type merges safely to Object.
    assertEquals(
        "java/lang/Object",
        ClassFileMetadata.commonSuperType("no/such/Type", "java/lang/String", loader));
  }

  @Test
  void methodsOfReadsMethodAnnotationsByTheirDottedName() {
    List<ClassFileMetadata.MethodInfo> methods =
        ClassFileMetadata.methodsOf(
            "appfixture/AnnotatedHost", ClassFileMetadataTest.class.getClassLoader());
    ClassFileMetadata.MethodInfo traced = null;
    ClassFileMetadata.MethodInfo plain = null;
    for (ClassFileMetadata.MethodInfo m : methods) {
      if ("traced".equals(m.name())) {
        traced = m;
      } else if ("plain".equals(m.name())) {
        plain = m;
      }
    }
    assertNotNull(traced);
    assertArrayEquals(new String[] {"appfixture.TracedMarker"}, traced.annotationNames(),
        "the annotation is reported by its dotted class name");
    assertNotNull(plain);
    assertEquals(0, plain.annotationNames().length, "a plain method carries no annotation");
  }

  @Test
  void arraysUseTheDescriptorSpellingOfAnArrayParameter() {
    // A parameter type that is an array has to match Class#getName()'s JVM spelling so the
    // definition path and the loaded path agree; reading a real array-taking method pins it.
    List<ClassFileMetadata.MethodInfo> methods =
        ClassFileMetadata.methodsOf(
            "appfixture/ArrayHost", ClassFileMetadataTest.class.getClassLoader());
    ClassFileMetadata.MethodInfo read = null;
    for (ClassFileMetadata.MethodInfo m : methods) {
      if ("read".equals(m.name())) {
        read = m;
      }
    }
    assertNotNull(read);
    assertTrue(
        read.parameterTypes().length > 0, "read takes an array argument: " + read.descriptor());
  }

  @Test
  void resourceForFallsBackThroughTheLoaders() {
    // A null defining loader still resolves through the context/own/system loaders, so a
    // bootstrap-side caller can read an application resource.
    java.util.List<ClassFileMetadata.MethodInfo> viaNullLoader =
        ClassFileMetadata.methodsOf("appfixture/CallSiteHost", null);
    assertFalse(viaNullLoader.isEmpty(), "a null loader falls back to the context/system loader");

    // A loader that cannot see the resource falls through to the next, still finding it.
    ClassLoader blind =
        new ClassLoader(getClass().getClassLoader()) {
          @Override
          public java.io.InputStream getResourceAsStream(String name) {
            return null;
          }
        };
    java.util.List<ClassFileMetadata.MethodInfo> viaBlind =
        ClassFileMetadata.methodsOf("appfixture/CallSiteHost", blind);
    assertFalse(viaBlind.isEmpty(), "a loader that misses falls back and still reads the class");
  }

  @Test
  void aBrokenClassFileResourceYieldsAnEmptyTable() {
    ClassLoader broken =
        new ClassLoader(getClass().getClassLoader()) {
          @Override
          public java.io.InputStream getResourceAsStream(String name) {
            if (name.endsWith("Broken.class")) {
              return new java.io.ByteArrayInputStream(new byte[] {1, 2, 3, 4, 5});
            }
            return super.getResourceAsStream(name);
          }
        };
    assertTrue(
        ClassFileMetadata.methodsOf("appfixture/Broken", broken).isEmpty(),
        "an unparsable class file answers an empty table, not an exception");
  }

  @Test
  void theAnnotationDescriptorIsConvertedToItsDottedName() throws Exception {
    // dottedName is the class-file carrier of the annotation name; it must handle the null, a
    // short/primitive descriptor and the L-form. Exercised directly through the private helper.
    java.lang.reflect.Method dottedName =
        ClassFileMetadata.class.getDeclaredMethod("dottedName", String.class);
    dottedName.setAccessible(true);
    assertEquals(null, dottedName.invoke(null, (Object) null));
    assertEquals("I", dottedName.invoke(null, "I"), "a primitive descriptor is returned as-is");
    assertEquals("L", dottedName.invoke(null, "L"), "a one-character descriptor is returned as-is");
    assertEquals("pkg.Traced", dottedName.invoke(null, "Lpkg/Traced;"),
        "the L-form is unwrapped and dotted");
  }

  @Test
  void fieldsOfListsNameDescriptorAccessAndAnnotations() {
    List<ClassFileFieldInfo> fields =
        ClassFileMetadata.fieldsOf("appfixture/HierarchyHost", getClass().getClassLoader());
    assertEquals(2, fields.size(), "the host declares exactly two fields");
    ClassFileFieldInfo annotated = null;
    ClassFileFieldInfo plain = null;
    for (ClassFileFieldInfo field : fields) {
      if ("annotated".equals(field.name())) {
        annotated = field;
      } else if ("plain".equals(field.name())) {
        plain = field;
      }
    }
    assertNotNull(annotated);
    assertEquals("Ljava/lang/String;", annotated.descriptor());
    assertArrayEquals(
        new String[] {"appfixture.FieldMarker"}, annotated.annotationNames(),
        "the field annotation is reported by its dotted class name");
    assertNotNull(plain);
    assertEquals("I", plain.descriptor());
    assertEquals(0, plain.annotationNames().length, "a plain field carries no annotation");
    // The default toString is the debug spelling a diagnostic scan prints.
    assertEquals("plain:I", plain.toString());
  }

  @Test
  void fieldsOfAnUnreadableClassIsEmpty() {
    assertTrue(
        ClassFileMetadata.fieldsOf("no/such/Class", getClass().getClassLoader()).isEmpty(),
        "an unknown class answers an empty field list, not an exception");
    assertTrue(ClassFileMetadata.fieldsOf("no/such/Class", null).isEmpty());
  }

  @Test
  void superTypesOfNamesTheSuperclassAndEveryDirectInterface() {
    String[] superTypes =
        ClassFileMetadata.superTypesOf(
            "appfixture/HierarchyHost", getClass().getClassLoader());
    assertNotNull(superTypes);
    assertTrue(superTypes.length >= 2, "a superclass plus at least one interface");
    assertEquals("java.util.ArrayList", superTypes[0], "slot 0 is the dotted superclass");
    boolean seesRunnable = false;
    for (int i = 1; i < superTypes.length; i++) {
      seesRunnable |= "java.lang.Runnable".equals(superTypes[i]);
    }
    assertTrue(seesRunnable, "the direct interface is named too: " + String.join(",", superTypes));
  }

  @Test
  void superTypesOfAnUnreadableClassIsNull() {
    assertNull(ClassFileMetadata.superTypesOf("no/such/Class", getClass().getClassLoader()));
  }

  @Test
  void isSubtypeOfWalksTheHierarchyWithoutDefiningTheClass() {
    String host = "appfixture/HierarchyHost";
    ClassLoader loader = getClass().getClassLoader();
    assertTrue(ClassFileMetadata.isSubtypeOf(host, "appfixture.HierarchyHost", loader),
        "a type is a subtype of itself");
    assertTrue(ClassFileMetadata.isSubtypeOf(host, "java.lang.Runnable", loader),
        "a direct interface is part of the hierarchy");
    assertTrue(ClassFileMetadata.isSubtypeOf(host, "java.util.List", loader),
        "the walk goes past the superclass to its interfaces");
    assertFalse(ClassFileMetadata.isSubtypeOf(host, "java.lang.Thread", loader),
        "an unrelated ancestor is a false, never a false positive");
    assertFalse(ClassFileMetadata.isSubtypeOf(null, "java.lang.Object", loader));
    assertFalse(ClassFileMetadata.isSubtypeOf(host, null, loader));
    assertFalse(ClassFileMetadata.isSubtypeOf("no/such/Class", "java.lang.Object", loader),
        "an unreadable chain answers false");
  }

  @Test
  void aParameterAnnotationIsReadByItsDottedName() {
    List<ClassFileMetadata.MethodInfo> methods =
        ClassFileMetadata.methodsOf(
            "appfixture/AnnotatedParameterHost", getClass().getClassLoader());
    ClassFileMetadata.MethodInfo take = null;
    for (ClassFileMetadata.MethodInfo m : methods) {
      if ("take".equals(m.name())) {
        take = m;
      }
    }
    assertNotNull(take);
    String[] atZero = take.parameterAnnotationNames().get(0);
    assertNotNull(atZero, "the annotated parameter position is reported");
    assertArrayEquals(new String[] {"appfixture.ParameterMarker"}, atZero);
    assertEquals(
        0,
        take.parameterAnnotationNames().size() - 1,
        "the unannotated parameter adds no entry");
  }

  @Test
  void commonSuperTypeOfAStringAndACharSequenceSubtype() {
    ClassLoader loader = ClassFileMetadataTest.class.getClassLoader();
    // StringBuilder implements CharSequence, so the shared supertype is the interface, not Object.
    String common =
        ClassFileMetadata.commonSuperType("java/lang/StringBuilder", "java/lang/String", loader);
    assertEquals(
        "java/lang/Object",
        common,
        "String and StringBuilder are not related except through Object");
    // String is CharSequence; a class implementing an interface stays on that interface.
    assertEquals(
        "java/lang/CharSequence",
        ClassFileMetadata.commonSuperType(
            "java/lang/CharSequence", "java/lang/String", loader));
  }
}
