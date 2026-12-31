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
        violations.addAll(checkReferences(clazz));
        scanned++;
      }
    }
    // The exact-name entries are just as parent-first as the prefixes, and a violation there breaks
    // exactly the same invariant — but the prefix walk above never reaches them. InterceptorHolder
    // (the single most important bridge class) is in this set, so leaving it unscanned meant a
    // parent-first class referencing the isolated engine could ship unnoticed. Scan each entry too.
    for (String clazz : parentFirstClasses) {
      String outer = clazz;
      if (!hasClassFile(outer)) {
        continue;
      }
      violations.addAll(checkReferences(outer));
      scanned++;
    }
    // The scan must actually see the framework classes; an empty scan would pass vacuously.
    assertTrue(scanned > 20, "the closure scan found only " + scanned + " classes; "
        + "check that the parent-first packages resolve from file: URLs on the test classpath");
    assertTrue(violations.isEmpty(),
        "a parent-first class references an isolated class (move the isolated class "
            + "parent-first or break the reference): " + violations);
  }

  /** The isolated-class references {@code clazz} makes, or an empty list. */
  private static List<String> checkReferences(String clazz) throws IOException {
    List<String> violations = new ArrayList<>();
    for (String ref : classReferences(clazz)) {
      if (!ref.startsWith("com.github.cc11001100.weavergirl.")) {
        continue;
      }
      if (ref.equals(clazz) || ref.startsWith(clazz + "$")) {
        continue; // the class itself and its nested types
      }
      if (AgentClassLoader.isParentFirst(ref)
          || AgentClassLoader.parentFirstClasses().contains(ref)
          || nestedOf(ref, AgentClassLoader.parentFirstClasses())) {
        continue;
      }
      violations.add(clazz + " -> " + ref);
    }
    return violations;
  }

  /** Whether a class file for the dotted name is on the test class path. */
  private static boolean hasClassFile(String dotted) {
    return ParentFirstClosureTest.class.getClassLoader()
        .getResource(dotted.replace('.', '/') + ".class") != null;
  }

  private static boolean nestedOf(String name, Set<String> parentFirstClasses) {
    int dollar = name.indexOf('$');
    return dollar > 0 && parentFirstClasses.contains(name.substring(0, dollar));
  }

  /**
   * Framework classes directly under {@code prefix} (prefix is a package with a trailing dot).
   *
   * <p>Enumerates {@code java.class.path} entries (directories and jars) and picks the ones whose
   * base name starts with the package path, filtering to classes directly in that package. This is
   * independent of class-loader resource lookups, which differ between a reactor directory build
   * and a jar resolved from {@code ~/.m2} (the CI case) — the variant the class-loader enumeration
   * missed.
   */
  private static List<String> classesInPackage(String prefix) throws IOException {
    String path = prefix.replace('.', '/'); // trailing slash, e.g. .../core/status/
    List<String> classes = new ArrayList<>();
    String classPath = System.getProperty("java.class.path", "");
    for (String entry : classPath.split(java.io.File.pathSeparator)) {
      if (entry.isEmpty()) {
        continue;
      }
      java.io.File file = new java.io.File(entry);
      if (file.isDirectory()) {
        java.io.File pkgDir = new java.io.File(file, path);
        collectFromDirectory(prefix, pkgDir, classes);
      } else if (file.isFile() && file.getName().endsWith(".jar")) {
        collectFromJar(prefix, path, file, classes);
      }
    }
    return classes;
  }

  private static void collectFromDirectory(String prefix, java.io.File dir, List<String> classes) {
    java.io.File[] children = dir.listFiles();
    if (children == null) {
      return;
    }
    for (java.io.File child : children) {
      String name = child.getName();
      if (name.endsWith(".class") && !name.equals("module-info.class")) {
        classes.add(prefix + name.substring(0, name.length() - ".class".length()));
      }
    }
  }

  private static void collectFromJar(
      String prefix, String path, java.io.File jarFile, List<String> classes) throws IOException {
    try (java.util.jar.JarFile jar = new java.util.jar.JarFile(jarFile)) {
      java.util.Enumeration<java.util.jar.JarEntry> entries = jar.entries();
      while (entries.hasMoreElements()) {
        String name = entries.nextElement().getName();
        if (!name.startsWith(path)) {
          continue;
        }
        String rest = name.substring(path.length());
        if (rest.indexOf('/') >= 0) {
          continue; // subpackage, not this package
        }
        if (rest.endsWith(".class") && !rest.equals("module-info.class")) {
          classes.add(prefix + rest.substring(0, rest.length() - ".class".length()));
        }
      }
    } catch (java.util.zip.ZipException notAJar) {
      // Some classpath entries are not readable zips; skip them.
    }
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
