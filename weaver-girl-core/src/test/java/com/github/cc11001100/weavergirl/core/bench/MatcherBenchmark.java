package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

/** JMH benchmarks for matcher performance. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Benchmark)
public class MatcherBenchmark {

  private ClassMatcher exactMatcher;
  private ClassMatcher patternMatcher;
  private MethodMatcher exactMethodMatcher;
  private MethodMatcher patternMethodMatcher;
  private MethodMatcher signatureMatcher;
  private MethodMatcher constructorMatcher;
  private Class<?>[] twoArgs;
  private Class<?>[] twoArgsMiss;

  @Setup
  public void setup() {
    exactMatcher = ClassMatcher.byName("com.example.Service");
    patternMatcher = ClassMatcher.byNamePattern("com\\.example\\..*Service");
    exactMethodMatcher = MethodMatcher.byName("execute");
    patternMethodMatcher = MethodMatcher.byNamePattern("exec.*");
    // The dispatch-time signature path: every intercepted invocation that the engine decided by
    // name re-checks the pointcut with parameter types, and a SIGNATURE matcher parses its pattern
    // on each of those calls.
    signatureMatcher = MethodMatcher.bySignature("process", "java.lang.String,int");
    constructorMatcher = MethodMatcher.byConstructor("java.lang.String");
    twoArgs = new Class<?>[] {String.class, int.class};
    twoArgsMiss = new Class<?>[] {String.class, long.class};
  }

  @Benchmark
  public boolean classMatcher_exactMatch() {
    return exactMatcher.matches("com.example.Service");
  }

  @Benchmark
  public boolean classMatcher_exactMiss() {
    return exactMatcher.matches("com.other.Service");
  }

  @Benchmark
  public boolean classMatcher_patternMatch() {
    return patternMatcher.matches("com.example.UserService");
  }

  @Benchmark
  public boolean classMatcher_patternMiss() {
    return patternMatcher.matches("com.other.Thing");
  }

  @Benchmark
  public boolean methodMatcher_exactMatch() {
    return exactMethodMatcher.matches("execute");
  }

  @Benchmark
  public boolean methodMatcher_patternMatch() {
    return patternMethodMatcher.matches("execute");
  }

  /** The signature path, hit: pattern parse plus one Class.getName() per parameter every call. */
  @Benchmark
  public boolean methodMatcher_signatureMatch() {
    return signatureMatcher.matches("process", twoArgs);
  }

  /** The signature path, miss on the last parameter type. */
  @Benchmark
  public boolean methodMatcher_signatureMiss() {
    return signatureMatcher.matches("process", twoArgsMiss);
  }

  /** A constructor matcher with one parameter type: the shape @OnConstructor dispatch uses. */
  @Benchmark
  public boolean methodMatcher_constructorMatch() {
    return constructorMatcher.matches("<init>", new Class<?>[] {String.class});
  }

  /** The extraction the engine performs per invocation before it calls the matcher. */
  @Benchmark
  public String[] parameterTypeNamesExtraction() {
    return new String[] {twoArgs[0].getName(), twoArgs[1].getName()};
  }
}
