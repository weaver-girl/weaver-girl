package com.github.cc11001100.weavergirl.core.taint;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Modifier;
import net.bytebuddy.agent.builder.AgentBuilder;
import org.junit.jupiter.api.Test;

/**
 * Tests for TaintInstrumentation named Transformer classes.
 *
 * <p>These tests verify that the anonymous transformers were converted to named static inner
 * classes, which are now properly testable and covered.
 */
class TaintInstrumentationTransformerTest {

  @Test
  void stringTransformer_isPublicStaticInnerClass() {
    Class<?> transformerClass = TaintTransformers.StringTransformer.class;
    assertTrue(Modifier.isPublic(transformerClass.getModifiers()));
    assertTrue(Modifier.isStatic(transformerClass.getModifiers()));
    assertTrue(transformerClass.getName().contains("$StringTransformer"));
  }

  @Test
  void stringBuilderTransformer_isPublicStaticInnerClass() {
    Class<?> transformerClass = TaintTransformers.StringBuilderTransformer.class;
    assertTrue(Modifier.isPublic(transformerClass.getModifiers()));
    assertTrue(Modifier.isStatic(transformerClass.getModifiers()));
    assertTrue(transformerClass.getName().contains("$StringBuilderTransformer"));
  }

  @Test
  void processBuilderTransformer_isPublicStaticInnerClass() {
    Class<?> transformerClass = TaintTransformers.ProcessBuilderTransformer.class;
    assertTrue(Modifier.isPublic(transformerClass.getModifiers()));
    assertTrue(Modifier.isStatic(transformerClass.getModifiers()));
    assertTrue(transformerClass.getName().contains("$ProcessBuilderTransformer"));
  }

  @Test
  void runtimeTransformer_isPublicStaticInnerClass() {
    Class<?> transformerClass = TaintTransformers.RuntimeTransformer.class;
    assertTrue(Modifier.isPublic(transformerClass.getModifiers()));
    assertTrue(Modifier.isStatic(transformerClass.getModifiers()));
    assertTrue(transformerClass.getName().contains("$RuntimeTransformer"));
  }

  @Test
  void allTransformers_implementAgentBuilderTransformer() {
    assertTrue(
        AgentBuilder.Transformer.class.isAssignableFrom(
            TaintTransformers.StringTransformer.class));
    assertTrue(
        AgentBuilder.Transformer.class.isAssignableFrom(
            TaintTransformers.StringBuilderTransformer.class));
    assertTrue(
        AgentBuilder.Transformer.class.isAssignableFrom(
            TaintTransformers.ProcessBuilderTransformer.class));
    assertTrue(
        AgentBuilder.Transformer.class.isAssignableFrom(TaintTransformers.RuntimeTransformer.class));
  }
}
