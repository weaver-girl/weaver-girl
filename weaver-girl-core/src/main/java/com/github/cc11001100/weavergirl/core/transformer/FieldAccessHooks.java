package com.github.cc11001100.weavergirl.core.transformer;

import com.github.cc11001100.weavergirl.api.interceptor.FieldInvocation;

import com.github.cc11001100.weavergirl.core.FieldAdvice;
import java.lang.reflect.Field;

/**
 * The hooks {@code FieldAccessWeaver} calls when a method body reads or writes a field directly.
 *
 * <p>An accessor rewrite can only see {@code getX}/{@code setX}; a field a plugin cares about may be
 * touched inside any method. These hooks are what the instruction-level rewrite lands on, and they
 * dispatch through the same {@link FieldAdvice} enter/exit pair the accessor path uses, so a field
 * interceptor cannot tell which of the two reached it.
 *
 * <p>Public because the woven code resolves them from the application's class loader.
 *
 * @since 1.0.0
 */
public final class FieldAccessHooks {

  private FieldAccessHooks() {}

  /** Reads a field's current value by name and descriptor, for the read hook's baseline. */
  private static final class FieldValues {
    static Object read(Object target, String ownerName, String fieldName, String descriptor) {
      try {
        Field field = resolveField(ownerName, fieldName);
        if (field == null) {
          return null;
        }
        field.setAccessible(true);
        return field.get(java.lang.reflect.Modifier.isStatic(field.getModifiers()) ? null : target);
      } catch (Throwable unavailable) {
        return null;
      }
    }
  }

  /**
   * A direct field read.
   *
   * @param target the instance, or null for a static field
   * @param ownerName the declaring class's internal name
   * @param fieldName the field's name
   * @param descriptor the field's JVM descriptor
   * @return the value the access should yield
   */
  public static Object read(Object target, String ownerName, String fieldName, String descriptor) {
    Object original = FieldValues.read(target, ownerName, fieldName, descriptor);
    try {
      Field field = resolveField(ownerName, fieldName);
      if (field == null) {
        return original;
      }
      FieldInvocation invocation = FieldAdvice.dispatchEnter(field.getDeclaringClass(), field, target, null);
      if (invocation == null) {
        return original;
      }
      // The read hook may replace the value; answer the original when it did not.
      return invocation.getReturnValue() == null ? original : invocation.getReturnValue();
    } catch (Throwable unavailable) {
      return original;
    }
  }

  /**
   * A direct field write.
   *
   * @param target the instance, or null for a static field
   * @param value the value about to be stored
   * @param ownerName the declaring class's internal name
   * @param fieldName the field's name
   * @param descriptor the field's JVM descriptor
   * @return the value to store instead
   */
  public static Object write(
      Object target, Object value, String ownerName, String fieldName, String descriptor) {
    try {
      Field field = resolveField(ownerName, fieldName);
      if (field == null) {
        return value;
      }
      FieldInvocation invocation = FieldAdvice.dispatchEnter(field.getDeclaringClass(), field, target, value);
      if (invocation == null) {
        return value;
      }
      // skipWrite or a replaced value both change what is stored; the accessor path answers the
      // same way, so a field interceptor behaves identically whichever route reached it.
      if (invocation.isWriteSkipped()) {
        return value;
      }
      Object replaced = invocation.getWriteValue();
      return replaced == null ? value : replaced;
    } catch (Throwable unavailable) {
      return value;
    }
  }

  /** Resolves the field by name and owner, or null when it cannot be found. */
  private static Field resolveField(String ownerName, String fieldName) {
    try {
      Class<?> owner =
          Class.forName(ownerName.replace('/', '.'), false,
              FieldAccessHooks.class.getClassLoader());
      Class<?> current = owner;
      while (current != null) {
        try {
          return current.getDeclaredField(fieldName);
        } catch (NoSuchFieldException notHere) {
          current = current.getSuperclass();
        }
      }
      return null;
    } catch (Throwable unavailable) {
      return null;
    }
  }
}
