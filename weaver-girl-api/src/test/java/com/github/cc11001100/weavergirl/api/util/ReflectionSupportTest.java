package com.github.cc11001100.weavergirl.api.util;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

/** Cached reflective lookup that never throws on a miss, and a quiet invoke. */
class ReflectionSupportTest {

  @Test
  void resolvesAndCachesAPublicMethod() {
    Method m1 = ReflectionSupport.method(String.class, "length");
    Method m2 = ReflectionSupport.method(String.class, "length");
    assertNotNull(m1);
    assertSame(m1, m2, "the same method is cached across calls");
  }

  @Test
  void aMissingMethodReturnsNullInsteadOfThrowing() {
    assertNull(ReflectionSupport.method(String.class, "noSuchMethod"));
    assertNull(ReflectionSupport.method(String.class, "noSuchMethod"));
    assertNull(ReflectionSupport.method(null, "length"));
  }

  @Test
  void invokeQuietlyRunsAndReturnsNullOnFailure() throws Exception {
    Method length = ReflectionSupport.method(String.class, "length");
    assertEquals(5, ReflectionSupport.invokeQuietly(length, "hello"));
    assertNull(ReflectionSupport.invokeQuietly(length, Integer.valueOf(3)));
    assertNull(ReflectionSupport.invokeQuietly(null, "hello"));
  }
}
