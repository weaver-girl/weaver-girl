package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Pins {@link TaintBridgeClasses} against what the bridge actually references.
 *
 * <p>The list is copied into a jar and appended to the bootstrap loader; a class missing from it is
 * invisible to the JDK classes that resolve the bridge, which surfaces as a {@code
 * NoClassDefFoundError} on the first request rather than at install time. This happened once: {@code
 * TaintBridge$EmptyScopeStack} was added to one of two hand-maintained copies of the list, and
 * {@code TaintBridge}'s static initialiser threw on the first {@code openScope}.
 */
class TaintBridgeClassesTest {

  private static final String TAINT = "com/github/cc11001100/weavergirl/api/taint/";

  @Test
  void everyListedResourceExistsOnTheClasspath() {
    for (String resource : TaintBridgeClasses.resources()) {
      assertNotNull(
          TaintBridgeClassesTest.class.getClassLoader().getResource(resource),
          "the bootstrap bridge jar would omit " + resource);
    }
  }

  @Test
  void noResourceIsListedTwice() {
    // The list is written straight into a jar; a duplicate entry throws ZipException ("duplicate
    // entry") and fails the whole install, which is not a "missing" class but just as fatal.
    java.util.Map<String, Integer> seen = new java.util.HashMap<String, Integer>();
    for (String resource : TaintBridgeClasses.resources()) {
      Integer count = seen.get(resource);
      seen.put(resource, count == null ? 1 : count + 1);
    }
    java.util.List<String> duplicated = new java.util.ArrayList<String>();
    for (java.util.Map.Entry<String, Integer> entry : seen.entrySet()) {
      if (entry.getValue() > 1) {
        duplicated.add(entry.getKey() + " x" + entry.getValue());
      }
    }
    assertTrue(duplicated.isEmpty(), "the bootstrap list repeats resources: " + duplicated);
  }

  @Test
  void everyNestedTypeOfTheBridgeIsListed() {
    // TaintBridge's static initialiser constructs EmptyScopeStack and its hot paths use Scope,
    // Range and SnapshotData. Any nested type it declares is therefore reachable from a JDK class
    // that resolves it through the bootstrap loader, so none may be omitted.
    for (Class<?> nested : TaintBridge.class.getDeclaredClasses()) {
      assertTrue(
          TaintBridgeClasses.classNames().contains(nested.getName()),
          "TaintBridge declares " + nested.getName() + " but the bootstrap list omits it");
    }
  }

  @Test
  void everyTaintClassTheBridgeReferencesIsListed() throws IOException {
    Set<String> referenced = new LinkedHashSet<String>();
    referenced.addAll(classReferences("TaintBridge.class"));
    referenced.addAll(classReferences("TaintPropagation.class"));
    referenced.addAll(classReferences("TaintConcat.class"));
    List<String> missing = new ArrayList<String>();
    for (String name : referenced) {
      if (!name.startsWith(TAINT)) {
        continue;
      }
      if (!TaintBridgeClasses.classNames().contains(name.replace('/', '.'))) {
        missing.add(name);
      }
    }
    assertTrue(
        missing.isEmpty(),
        "the bridge references taint classes that the bootstrap list omits: " + missing);
  }

  @Test
  void theRefusalExceptionIsListedForRasp() {
    // Not referenced from the bridge's constant pool: the woven sink check in a JDK class throws
    // it, and that class resolves the exception type through the bootstrap loader.
    assertTrue(
        TaintBridgeClasses.classNames().contains(TaintBlockedException.class.getName()),
        "a woven refusal throws TaintBlockedException, so it has to be bootstrap-resolvable");
  }

  @Test
  void resourcesAreCopiedSoCallersCannotMutateTheCanonicalList() {
    String[] first = TaintBridgeClasses.resources();
    String[] second = TaintBridgeClasses.resources();
    assertFalse(first == second);
    assertEquals(second.length, first.length);
    first[0] = "mutated";
    assertEquals(TaintBridgeClasses.resources()[0], second[0]);
  }

  /** Class names (internal form) referenced by a class file's constant pool. */
  private static Set<String> classReferences(String simpleResource) throws IOException {
    // A relative name resolves against the package of this test class, not the taint package.
    InputStream in =
        TaintBridgeClassesTest.class.getClassLoader().getResourceAsStream(TAINT + simpleResource);
    assertNotNull(in, "missing class file " + TAINT + simpleResource);
    DataInputStream data = new DataInputStream(in);
    try {
      data.readInt();
      data.readUnsignedShort();
      data.readUnsignedShort();
      int count = data.readUnsignedShort();
      String[] utf8 = new String[count];
      int[] classNameIndex = new int[count];
      int classCount = 0;
      for (int i = 1; i < count; i++) {
        int tag = data.readUnsignedByte();
        switch (tag) {
          case 1:
            utf8[i] = data.readUTF();
            break;
          case 7:
            // A Class entry holds a u2 name index; keep the Utf8 index, not the entry's own.
            classNameIndex[classCount++] = data.readUnsignedShort();
            break;
          case 8:
          case 16:
          case 19:
          case 20:
            data.readUnsignedShort();
            break;
          case 9:
          case 10:
          case 11:
          case 12:
          case 17:
          case 18:
            data.readUnsignedShort();
            data.readUnsignedShort();
            break;
          case 3:
          case 4:
            data.readInt();
            break;
          case 5:
          case 6:
            data.readLong();
            i++; // an eight-byte constant occupies two pool slots
            break;
          case 15:
            data.readUnsignedByte();
            data.readUnsignedShort();
            break;
          default:
            throw new IOException("unknown constant pool tag " + tag + " at " + i);
        }
      }
      Set<String> names = new LinkedHashSet<String>();
      for (int k = 0; k < classCount; k++) {
        String name = utf8[classNameIndex[k]];
        assertNotNull(name, "class entry without a name in " + simpleResource);
        names.add(name);
      }
      return names;
    } finally {
      data.close();
    }
  }
}
