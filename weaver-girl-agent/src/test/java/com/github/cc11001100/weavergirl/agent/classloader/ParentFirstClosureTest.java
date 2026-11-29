package com.github.cc11001100.weavergirl.agent.classloader;

import static org.junit.jupiter.api.Assertions.*;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The parent-first set must be closed: a parent-first class may only reference the parent-first set
 * (and the JDK / relocated slf4j). A parent-first class that references an isolated class fails to
 * load on the system loader, or silently loads a second copy of that class.
 *
 * <p>This walks every class in every parent-first package (read from the resources on the test
 * classpath) and checks every {@code weavergirl.*} constant-pool reference against
 * {@link AgentClassLoader#isParentFirst(String)}. It is the general form of
 * {@code AdviceBridgeClosureTest}, which covers only the advice classes.
 */
class ParentFirstClosureTest {

  @Test
  void everyParentFirstClassReferencesOnlyParentFirstClasses() throws Exception {
    Set<String> prefixes = AgentClassLoader.parentFirstPrefixes();
    Set<String> parentFirstClasses = AgentClassLoader.parentFirstClasses();

    List<String> violations = new ArrayList<>();
    int scanned = 0;
    for (String prefix : prefixes) {
      // Only inspect our own framework packages, not JDK / relocated-slf4j prefixes.
      if (!prefix.startsWith("com.github.cc11001100.weavergirl.")) {
        continue;
      }
      for (String clazz : classesInPackage(prefix)) {
        scanned++;
        for (String ref : classReferences(clazz)) {
          if (!ref.startsWith("com.github.cc11001100.weavergirl.")) {
            continue;
          }
          if (ref.equals(clazz) || ref.startsWith(clazz + "$")) {
            continue; // the class itself and its nested types
          }
          if (AgentClassLoader.isParentFirst(ref) || parentFirstClasses.contains(ref)
              || nestedOf(ref, parentFirstClasses)) {
            continue;
          }
          violations.add(clazz + " -> " + ref);
        }
      }
    }
    // The scan must actually see the framework classes; an empty scan would pass vacuously.
    assertTrue(scanned > 20, "the closure scan found only " + scanned + " classes; "
        + "check that the parent-first packages resolve from file: URLs on the test classpath");
    assertTrue(violations.isEmpty(),
        "a parent-first class references an isolated class (move the isolated class "
            + "parent-first or break the reference): " + violations);
  }

  private static boolean nestedOf(String name, Set<String> parentFirstClasses) {
    int dollar = name.indexOf('$');
    return dollar > 0 && parentFirstClasses.contains(name.substring(0, dollar));
  }

  /** Framework classes directly under {@code prefix} (prefix is a package with a trailing dot). */
  private static List<String> classesInPackage(String prefix) throws IOException {
    String path = prefix.replace('.', '/');
    ClassLoader loader = ParentFirstClosureTest.class.getClassLoader();
    java.net.URL dir = loader.getResource(path);
    List<String> classes = new ArrayList<>();
    if (dir == null) {
      return classes; // package not on the test classpath (e.g. part of the agent jar only)
    }
    // The test classpath exposes class files as file: URLs (target/classes); walk the directory.
    java.io.File file = new java.io.File(dir.getPath());
    if (!file.isDirectory()) {
      return classes;
    }
    java.io.File[] children = file.listFiles();
    if (children == null) {
      return classes;
    }
    for (java.io.File child : children) {
      String name = child.getName();
      if (name.endsWith(".class") && !name.equals("module-info.class")) {
        classes.add(prefix + name.substring(0, name.length() - ".class".length()));
      }
    }
    return classes;
  }

  /** Every CONSTANT_Class name in the class file's constant pool. */
  private static List<String> classReferences(String className) throws IOException {
    String resource = className.replace('.', '/') + ".class";
    try (InputStream in = ParentFirstClosureTest.class.getClassLoader().getResourceAsStream(resource)) {
      if (in == null) {
        return new ArrayList<>();
      }
      return readClassConstantPool(new DataInputStream(in));
    }
  }

  private static List<String> readClassConstantPool(DataInputStream in) throws IOException {
    if (in.readInt() != 0xCAFEBABE) {
      return new ArrayList<>();
    }
    in.readUnsignedShort(); // minor
    in.readUnsignedShort(); // major
    int count = in.readUnsignedShort();
    String[] utf8 = new String[count];
    List<String> classIndices = new ArrayList<>();
    for (int i = 1; i < count; i++) {
      int tag = in.readUnsignedByte();
      switch (tag) {
        case 1: utf8[i] = in.readUTF(); break;
        case 7: classIndices.add(String.valueOf(in.readUnsignedShort())); break;
        case 8: case 16: case 19: case 20: in.readUnsignedShort(); break;
        case 15: in.readUnsignedByte(); in.readUnsignedShort(); break;
        case 3: case 4: case 9: case 10: case 11: case 12: case 17: case 18: in.readInt(); break;
        case 5: case 6: in.readLong(); i++; break;
        default: return new ArrayList<>();
      }
    }
    List<String> result = new ArrayList<>();
    for (String idx : classIndices) {
      String name = utf8[Integer.parseInt(idx)];
      if (name != null) {
        result.add(name.replace('/', '.'));
      }
    }
    return result;
  }
}
