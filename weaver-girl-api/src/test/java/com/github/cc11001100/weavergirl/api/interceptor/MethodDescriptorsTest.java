package com.github.cc11001100.weavergirl.api.interceptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

/**
 * Descriptor parsing and lazy {@link Method} resolution. The woven advice describes a join point by
 * a descriptor constant, so every branch here runs at runtime for a real interception; a malformed
 * descriptor must answer "unusable" rather than throw.
 */
class MethodDescriptorsTest {

  interface Greeter {
    default String greet(String name) {
      return "hi " + name;
    }
  }

  static class Base {
    public String inherited(String value) {
      return value;
    }
  }

  static class Impl extends Base implements Greeter {
    private int secret(int value) {
      return value;
    }

    public int[] arrayArg(String[] names, int count) {
      return new int[] {count, names.length};
    }

    public void noArgs() {}
  }

  @Test
  void resolvesADeclaredMethodAndCachesIt() {
    Method first = MethodDescriptors.resolve(Impl.class, "noArgs", "()V");
    assertNotNull(first);
    assertEquals("noArgs", first.getName());
    // The second lookup is a cache hit and returns the same instance.
    assertSame(first, MethodDescriptors.resolve(Impl.class, "noArgs", "()V"));
  }

  @Test
  void resolvesInheritedAndPrivateAndInterfaceDefaultMethods() {
    assertNotNull(
        MethodDescriptors.resolve(Impl.class, "inherited", "(Ljava/lang/String;)Ljava/lang/String;"),
        "a method declared on a superclass is found by walking the hierarchy");
    assertNotNull(MethodDescriptors.resolve(Impl.class, "secret", "(I)I"),
        "getDeclaredMethod reaches a private method");
    assertNotNull(MethodDescriptors.resolve(Impl.class, "greet", "(Ljava/lang/String;)Ljava/lang/String;"),
        "an interface default method is found through the interface walk");
  }

  @Test
  void anUnknownMethodOrMalformedDescriptorAnswersNull() {
    assertNull(MethodDescriptors.resolve(Impl.class, "missing", "()V"));
    assertNull(MethodDescriptors.resolve(Impl.class, "noArgs", "not-a-descriptor"));
    // "()" has no closing return type, so parameterTypes accepts it as zero-parameter and
    // getDeclaredMethod still finds noArgs() — a quirk of the parser, pinned here so a change is
    // deliberate. The genuinely unusable shapes follow.
    assertNotNull(MethodDescriptors.resolve(Impl.class, "noArgs", "()"));
    assertNull(MethodDescriptors.resolve(Impl.class, "noArgs", ""));
    assertNull(MethodDescriptors.resolve(Impl.class, "noArgs", null));
    assertNull(MethodDescriptors.resolve(Impl.class, "arrayArg", "(Ljava/lang/String;)I"),
        "a descriptor whose arity does not match the real method finds nothing");
  }

  @Test
  void everyPrimitiveAndArrayReturnTypeParses() {
    assertSame(boolean.class, MethodDescriptors.returnType(Impl.class, "()Z"));
    assertSame(void.class, MethodDescriptors.returnType(Impl.class, "()V"));
    assertSame(int.class, MethodDescriptors.returnType(Impl.class, "(J)I"));
    assertSame(double.class, MethodDescriptors.returnType(Impl.class, "()D"));
    assertSame(byte.class, MethodDescriptors.returnType(Impl.class, "()B"));
    assertSame(char.class, MethodDescriptors.returnType(Impl.class, "()C"));
    assertSame(short.class, MethodDescriptors.returnType(Impl.class, "()S"));
    assertSame(long.class, MethodDescriptors.returnType(Impl.class, "()J"));
    assertSame(float.class, MethodDescriptors.returnType(Impl.class, "()F"));
    assertSame(boolean.class, MethodDescriptors.returnType(Impl.class, "()Z"));
    assertSame(String.class, MethodDescriptors.returnType(Impl.class, "()Ljava/lang/String;"));
    assertSame(String[].class, MethodDescriptors.returnType(Impl.class, "()[Ljava/lang/String;"));
    assertSame(int[][].class, MethodDescriptors.returnType(Impl.class, "()[[I"));
  }

  @Test
  void anUnusableReturnDescriptorAnswersVoid() {
    assertSame(void.class, MethodDescriptors.returnType(Impl.class, null));
    assertSame(void.class, MethodDescriptors.returnType(Impl.class, ""));
    assertSame(void.class, MethodDescriptors.returnType(Impl.class, "missing-paren"));
    assertSame(void.class, MethodDescriptors.returnType(Impl.class, "()"));
    assertSame(void.class, MethodDescriptors.returnType(Impl.class, "()X"));
    assertSame(void.class, MethodDescriptors.returnType(Impl.class, "()Lno/such/Type;"),
        "a return type that cannot be loaded degrades to void, not an exception");
  }

  @Test
  void parameterTypesParseEveryShape() {
    Class<?>[] none = MethodDescriptors.parameterTypesOf(Impl.class, "()V");
    assertEquals(0, none.length);

    Class<?>[] mixed =
        MethodDescriptors.parameterTypesOf(Impl.class, "(Ljava/lang/String;I[[J[Z)V");
    assertEquals(4, mixed.length);
    assertSame(String.class, mixed[0]);
    assertSame(int.class, mixed[1]);
    assertSame(long[][].class, mixed[2]);
    assertSame(boolean[].class, mixed[3]);

    // An unusable descriptor answers the empty array, never null, from the public entry point.
    assertEquals(0, MethodDescriptors.parameterTypesOf(Impl.class, "make-believe").length);
    assertEquals(0, MethodDescriptors.parameterTypesOf(Impl.class, "(Lunclosed)V").length);
    assertEquals(0, MethodDescriptors.parameterTypesOf(Impl.class, "([)V").length);
    assertEquals(0, MethodDescriptors.parameterTypesOf(Impl.class, "(X)V").length);
    assertNull(MethodDescriptors.parameterTypes(Impl.class, null),
        "the package-private parser reports unusable as null");
  }

  @Test
  void resolvesArrayParameterMethods() {
    assertNotNull(
        MethodDescriptors.resolve(
            Impl.class, "arrayArg", "([Ljava/lang/String;I)[I"),
        "array component and return types round-trip through the descriptor");
  }

  @Test
  void manyDistinctMissesDoNotDisturbARealResolution() {
    for (int i = 0; i < 5_000; i++) {
      assertNull(MethodDescriptors.resolve(Impl.class, "cap-" + i, "()V"));
    }
    assertNotNull(MethodDescriptors.resolve(Impl.class, "noArgs", "()V"),
        "the cache still serves a real method after many misses");
  }
}
