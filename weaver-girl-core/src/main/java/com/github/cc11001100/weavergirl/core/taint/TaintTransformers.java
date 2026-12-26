package com.github.cc11001100.weavergirl.core.taint;

import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.matcher.ElementMatchers;

/**
 * The six {@code AgentBuilder.Transformer}s that install the taint advice on {@code String},
 * {@code StringBuilder}/{@code StringBuffer}, the JDK executors, {@code ProcessBuilder} and
 * {@code Runtime}. Split out of {@code TaintInstrumentation}, which keeps {@code install()} and
 * {@code instrumentJdk()} (which instantiate these).
 *
 * @since 1.0.0
 */
public final class TaintTransformers {

  private TaintTransformers() {}

  public static class StringTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> typeBuilder,
        net.bytebuddy.description.type.TypeDescription typeDescription,
        ClassLoader classLoader,
        net.bytebuddy.utility.JavaModule module,
        java.security.ProtectionDomain protectionDomain) {
      return typeBuilder
          .visit(
              Advice.to(TaintAdvice.StringConcatAdvice.class)
                  .on(named("concat").and(takesArguments(String.class))))
          .visit(
              Advice.to(TaintAdvice.StringSubstringAdvice.class)
                  .on(named("substring").and(takesArguments(int.class, int.class))))
          .visit(
              Advice.to(TaintAdvice.StringSubstringBeginAdvice.class)
                  .on(named("substring").and(takesArguments(int.class))))
          // Transforms that produce a new string: whole-result propagation keeps the flow even
          // when the source offsets cannot be mapped cheaply.
          // trim/strip cut a window off the receiver: the removed characters are known, so the
          // slices move instead of being re-stamped whole (a payload that lay in the whitespace
          // loses its mark).
          .visit(Advice.to(TaintAdvice.StringTrimAdvice.class).on(named("trim")))
          .visit(Advice.to(TaintAdvice.StringTrimAdvice.class).on(named("strip")))
          .visit(Advice.to(TaintAdvice.StringTrimAdvice.class).on(named("stripLeading")))
          .visit(Advice.to(TaintAdvice.StringTrimAdvice.class).on(named("stripTrailing")))
          // indent(n) rewrites line starts: a clean prefix per line moves by the added spaces, so
          // the window is not a plain trim. Whole-value inheritance keeps the flow (the offsets
          // are not recoverable from the arguments alone); before this it kept none.
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("indent")))
          // stripIndent removes a common leading run it computes internally; same reasoning.
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("stripIndent")))
          // translateEscapes backslash-decodes the receiver in place: the decoded text is the
          // attacker's data rendered, so it inherits the whole receiver.
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("translateEscapes")))
          // repeat(n) lays the receiver down n times: each copy re-uses the receiver's slices at a
          // shifted offset, so the rebuild is exact rather than a whole-result stamp. Java 11+.
          .visit(
              Advice.to(TaintAdvice.StringRepeatAdvice.class)
                  .on(named("repeat").and(takesArguments(int.class))))
          // subSequence(begin,end) is a window of the receiver: slices move instead of the whole
          // result being stamped.
          .visit(
              Advice.to(TaintAdvice.StringSubSequenceAdvice.class)
                  .on(named("subSequence").and(takesArguments(int.class, int.class))))
          .visit(
              Advice.to(TaintAdvice.StringDerivedAdvice.class)
                  .on(named("subSequence").and(ElementMatchers.takesArguments(0))))
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("toUpperCase")))
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("toLowerCase")))
          // replace(CharSequence, CharSequence) rebuilds the text from two literals, so the new
          // offsets can be recovered exactly; the regex overloads stay whole-value.
          .visit(
              Advice.to(TaintAdvice.StringReplaceAdvice.class)
                  .on(named("replace")
                      .and(takesArguments(CharSequence.class, CharSequence.class))))
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("replace")))
          .visit(
              Advice.to(TaintAdvice.StringReplaceAllAdvice.class)
                  .on(named("replaceAll").and(ElementMatchers.returns(String.class))))
          .visit(
              Advice.to(TaintAdvice.StringReplaceAllAdvice.class)
                  .on(named("replaceFirst").and(ElementMatchers.returns(String.class))))
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("replaceFirst")))
          .visit(Advice.to(TaintAdvice.StringJoinAdvice.class).on(named("join")))
          // Array round trips: a string copied into chars (or bytes) and back keeps the flow.
          .visit(
              Advice.to(TaintAdvice.StringArrayConstructorAdvice.class)
                  .on(
                      ElementMatchers.isConstructor()
                          .and(
                              ElementMatchers.takesArgument(0, char[].class)
                                  .or(ElementMatchers.takesArgument(0, byte[].class)))))
          .visit(
              Advice.to(TaintAdvice.StringToCharArrayAdvice.class)
                  .on(named("toCharArray").and(takesArguments(0))))
          .visit(
              Advice.to(TaintAdvice.StringGetBytesAdvice.class)
                  .on(named("getBytes").and(ElementMatchers.returns(byte[].class))))
          // getChars writes into a caller-owned array instead of allocating a new one.
          .visit(
              Advice.to(TaintAdvice.StringGetCharsAdvice.class)
                  .on(
                      named("getChars")
                          .and(
                              takesArguments(
                                  int.class, int.class, char[].class, int.class))))
          // charAt hands out a primitive; register the character's value so a later append(char)
          // (the per-character rebuild) finds its origin. R7, 2026-12-10.
          .visit(
              Advice.to(TaintAdvice.StringCharAtAdvice.class)
                  .on(named("charAt").and(takesArguments(int.class).and(ElementMatchers.returns(char.class)))))
          // length() is a number derived from attacker data: a later "id-" + s.length() render
          // must keep the flow. Registered, never treated as attacker text itself (R8).
          .visit(
              Advice.to(TaintAdvice.StringLengthAdvice.class)
                  .on(named("length").and(takesArguments(0).and(ElementMatchers.returns(int.class)))))
          // Copy constructors: String(String|StringBuilder|StringBuffer|CharSequence) and
          // String(int[] codePoints). The result inherits the argument's flow.
          .visit(
              Advice.to(TaintAdvice.StringCharSequenceConstructorAdvice.class)
                  .on(
                      ElementMatchers.isConstructor()
                          .and(
                              ElementMatchers.takesArgument(0, java.lang.String.class)
                                  .or(ElementMatchers.takesArgument(0, java.lang.StringBuilder.class))
                                  .or(ElementMatchers.takesArgument(0, java.lang.StringBuffer.class))
                                  .or(ElementMatchers.takesArgument(0, java.lang.CharSequence.class)))))
          .visit(
              Advice.to(TaintAdvice.StringCodePointConstructorAdvice.class)
                  .on(ElementMatchers.isConstructor().and(ElementMatchers.takesArgument(0, int[].class))))
          // String.intern() hands back a canonical instance of the same text.
          .visit(Advice.to(TaintAdvice.StringDerivedAdvice.class).on(named("intern")))
          // String.valueOf(object/char[]) is the non-concat way application code renders a value.
          .visit(
              Advice.to(TaintAdvice.StringValueOfAdvice.class)
                  .on(named("valueOf").and(ElementMatchers.returns(String.class)))
          )
          // The static deformation points: format loses offsets, split scatters slices across
          // pieces. Both keep tainted-ness on the whole result, so a value transformed on the way
          // to a sink no longer silently loses its mark.
          .visit(
              Advice.to(TaintAdvice.StringFormatAdvice.class)
                  .on(
                      named("format")
                          .and(ElementMatchers.returns(String.class))
                          .and(
                              ElementMatchers.takesArguments(String.class, Object[].class)
                                  .or(
                                      ElementMatchers.takesArguments(
                                          java.util.Locale.class,
                                          String.class,
                                          Object[].class)))))
          .visit(
              Advice.to(TaintAdvice.StringSplitExactAdvice.class)
                  .on(named("split").and(ElementMatchers.returns(String[].class))))
          // codePoints()/chars() hand out a primitive stream: the stream object carries the
          // receiver's marks so IntStream.toArray() can stamp the int[] it builds.
          .visit(
              Advice.to(TaintAdvice.StringCodePointsAdvice.class)
                  .on(named("codePoints").and(takesArguments(0))))
          .visit(
              Advice.to(TaintAdvice.StringCodePointsAdvice.class)
                  .on(named("chars").and(takesArguments(0))))
          // lines()/splitAsStream() hand out a reference stream whose elements are windows of the
          // receiver; the split happens inside the JDK, so the stream is linked to the receiver
          // and the terminal's elements inherit it (see StreamElementTransformer).
          .visit(
              Advice.to(TaintAdvice.StringLinesAdvice.class)
                  .on(named("lines").and(takesArguments(0))))
          .visit(
              Advice.to(TaintAdvice.StringLinesAdvice.class)
                  .on(named("splitAsStream").and(takesArguments(java.util.regex.Pattern.class))))
          // intern() is native; the advice never runs, and the call-site transformer
          // (TaintInternTransformer) is what carries the flow to the pooled instance.
          ;
    }
  }

  /**
   * The reference-stream terminals a linked stream ({@code String.lines()}, {@code splitAsStream})
   * is read through. Only the terminal that hands elements to the application is woven: an
   * arbitrary {@code map}/{@code filter} body is application code whose own hooks cover it, and
   * stamping there would mark values the pipeline transformed.
   *
   * <p>{@code ReferencePipeline} is the abstract base every reference stream extends, so weaving
   * it covers the JDK's head/pipeline pair and a call the application makes whether or not a
   * intermediate stage intervened (the link travels on the stream object).
   */
  public static class ReferenceStreamTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> tb,
        net.bytebuddy.description.type.TypeDescription td, ClassLoader cl,
        net.bytebuddy.utility.JavaModule m, java.security.ProtectionDomain pd) {
      return tb.visit(
          Advice.to(TaintAdvice.ReferenceStreamAdvice.class)
              .on(
                  named("toArray")
                      .or(named("findFirst"))
                      .or(named("findAny"))
                      .or(named("reduce"))
                      .or(named("collect"))));
    }
  }

  /**
   * The boxed primitives' parsers and renderers. A number has no identity to mark, but the request
   * that parsed it can: the value is registered in the request's number registry, and rendering it
   * again (or comparing it back to a Text node) finds the registration. The same transformer is
   * applied to every wrapper; each advice names only the overloads that exist on that class.
   */
  public static class NumberTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> tb,
        net.bytebuddy.description.type.TypeDescription td, ClassLoader cl,
        net.bytebuddy.utility.JavaModule m, java.security.ProtectionDomain pd) {
      return tb
          .visit(Advice.to(TaintAdvice.NumberParseAdvice.class)
              .on(named("parseInt").or(named("parseLong")).or(named("parseShort"))
                  .or(named("parseByte")).or(named("parseDouble")).or(named("parseFloat"))
                  .or(named("parseBoolean")).or(named("valueOf"))))
          .visit(Advice.to(TaintAdvice.WrapperToStringAdvice.class)
              .on(named("toString").and(ElementMatchers.returns(String.class))))
          // toHexString / toOctalString / toBinaryString / toUnsignedString: a static render of a
          // primitive numeric value the per-character encoder produces. The result inherits the
          // value's registration; nothing else in the JDK turns a char code back into text.
          // Character.toString(int codePoint)/toString(char) rides the same "render a registered
          // primitive to text" shape; the other wrappers simply do not declare those overloads.
          .visit(Advice.to(TaintAdvice.WrapperToStringAdvice.class)
              .on(named("toHexString").or(named("toOctalString")).or(named("toBinaryString"))
                  .or(named("toUnsignedString").and(ElementMatchers.returns(String.class)))
                  .or(named("toString").and(ElementMatchers.takesArguments(int.class)
                      .and(ElementMatchers.returns(String.class))))
                  .or(named("toString").and(ElementMatchers.takesArguments(char.class)
                      .and(ElementMatchers.returns(String.class))))))
          // Character.toChars(int): the code point rendered back to the characters it encodes, so
          // the per-character rebuild path keeps the flow. Its result is a char[], which the
          // String-rendering advice above cannot project onto; this one marks the array instead.
          .visit(
              Advice.to(TaintAdvice.CharacterToCharsAdvice.class)
                  .on(ElementMatchers.named("toChars")
                      .and(ElementMatchers.takesArguments(int.class))
                      .and(ElementMatchers.returns(char[].class))));
    }
  }

  /**
   * {@code IntStream.toArray()} on a {@link java.util.stream.IntPipeline} (which every
   * {@code String.codePoints()} stream is): the int[] inherits the stream's marks. No other
   * primitive stream is hooked, so a random {@code IntStream} costs nothing.
   */
  public static class IntPipelineTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> tb,
        net.bytebuddy.description.type.TypeDescription td, ClassLoader cl,
        net.bytebuddy.utility.JavaModule m, java.security.ProtectionDomain pd) {
      return tb.visit(
          Advice.to(TaintAdvice.IntStreamToArrayAdvice.class)
              .on(named("toArray").and(takesArguments(0))))
          // appendCodePoint(int) renders a code point back to text: the value's registration is
          // its origin (StringBuilder.appendCodePoint, the code-point round trip).
          .visit(Advice.to(TaintAdvice.CodePointAppendAdvice.class)
              .on(named("appendCodePoint").and(takesArguments(int.class))));
    }
  }

  /**
   * The JDK byte-stream plumbing a compressed payload travels through: the compressed array is
   * read by a {@code GZIPInputStream} into a buffer, written to a {@code ByteArrayOutputStream},
   * and turned into the decompressed text. Each hop is a pointer, not a copy of every byte; see
   * {@link TaintBridge#setVia}.
   */
  public static class StreamTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> tb,
        net.bytebuddy.description.type.TypeDescription td, ClassLoader cl,
        net.bytebuddy.utility.JavaModule m, java.security.ProtectionDomain pd) {
      // The read half: a ByteArrayInputStream was linked to the array it wraps by the constructor
      // advice below, and a read fills the caller's buffer from that array. Without it the
      // getBytes -> ByteArrayInputStream -> read(byte[]) cop-out ends clean (gap 2 in
      // docs/taint-weaving-gaps.md). ByteArrayOutputStream has no read method, so the matcher
      // simply finds nothing there.
      return tb
          .visit(Advice.to(TaintAdvice.ByteArrayStreamConstructorAdvice.class)
              .on(ElementMatchers.isConstructor()))
          .visit(Advice.to(TaintAdvice.ByteArrayOutputStreamWriteAdvice.class)
              .on(named("write").and(takesArguments(byte[].class, int.class, int.class))))
          .visit(Advice.to(TaintAdvice.ByteArrayOutputStreamToArrayAdvice.class)
              .on(named("toByteArray").and(takesArguments(0))))
          .visit(Advice.to(TaintAdvice.ByteArrayOutputStreamToStringAdvice.class)
              .on(named("toString").and(ElementMatchers.returns(String.class))))
          .visit(Advice.to(TaintAdvice.StreamReadAdvice.class)
              .on(named("read").and(takesArguments(byte[].class, int.class, int.class))))
          .visit(Advice.to(TaintAdvice.StreamReadArrayAdvice.class)
              .on(named("read").and(takesArguments(byte[].class))));
    }
  }

  /**
   * A filter stream reads whatever the stream it wraps read, and a deflater writes compressed
   * bytes to the stream it wraps; both links are recorded on construction, and the write/read
   * windows are stamped when they happen.
   */
  /**
   * The text readers built on a byte stream: a line/UTF read returns a fresh String decoded from
   * the stream it wraps, so it inherits that stream's marks (see
   * {@link TaintAdvice.ReaderReadAdvice}). {@code BufferedReader} reaches this transform through
   * {@code FilterStreamTransformer}'s constructor link and {@code read(byte[],int,int)} here.
   */
  public static class ReaderTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> tb,
        net.bytebuddy.description.type.TypeDescription td, ClassLoader cl,
        net.bytebuddy.utility.JavaModule m, java.security.ProtectionDomain pd) {
      return tb
          .visit(Advice.to(TaintAdvice.WrapStreamConstructorAdvice.class)
              .on(ElementMatchers.isConstructor().and(takesArguments(java.io.InputStream.class))))
          .visit(Advice.to(TaintAdvice.WrapStreamConstructorAdvice.class)
              .on(ElementMatchers.isConstructor()
                  .and(takesArguments(java.io.Reader.class))))
          .visit(Advice.to(TaintAdvice.ReaderReadAdvice.class)
              .on(named("readLine").and(takesArguments(0))))
          .visit(Advice.to(TaintAdvice.ReaderReadAdvice.class)
              .on(named("readUTF").and(takesArguments(0))));
    }
  }

  public static class FilterStreamTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> tb,
        net.bytebuddy.description.type.TypeDescription td, ClassLoader cl,
        net.bytebuddy.utility.JavaModule m, java.security.ProtectionDomain pd) {
      // Only the read side is woven on a wrapping stream: GZIPOutputStream's constructor runs
      // Deflater.init, a native intrinsic that a rewritten constructor makes the JIT miscompile
      // (SIGSEGV, docs/taint-problems/09). The write side of a compressed stream is therefore
      // left alone; a compressed payload's mark is recorded by the ByteArrayOutputStream it
      // eventually lands in, not by the deflater.
      return tb
          .visit(Advice.to(TaintAdvice.WrapStreamConstructorAdvice.class)
              .on(ElementMatchers.isConstructor().and(takesArguments(java.io.InputStream.class))))
          .visit(Advice.to(TaintAdvice.StreamReadAdvice.class)
              .on(named("read").and(takesArguments(byte[].class, int.class, int.class))))
          .visit(Advice.to(TaintAdvice.StreamReadArrayAdvice.class)
              .on(named("read").and(takesArguments(byte[].class))))
          // A wrapped stream might also be written through (BufferedOutputStream,
          // PipedOutputStream, FilterOutputStream): the write window is stamped on the wrapped
          // stream, so the read half on the other end still resolves the origin.
          .visit(Advice.to(TaintAdvice.StreamWriteAdvice.class)
              .on(named("write").and(
                  takesArguments(byte[].class).or(takesArguments(byte[].class, int.class, int.class)))));
    }
  }

  /** {@code Arrays.copyOf(char[],int)}: the new array carries the source window's taint. */
  /**
   * {@code java.util.Base64}'s encoder and decoder: every encode/decode result is re-marked from
   * its input, because decoding attacker data re-exposes it and an offset rebuild is impossible.
   */
  public static class Base64Transformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> typeBuilder,
        net.bytebuddy.description.type.TypeDescription typeDescription,
        ClassLoader classLoader,
        net.bytebuddy.utility.JavaModule module,
        java.security.ProtectionDomain protectionDomain) {
      return typeBuilder.visit(
          Advice.to(TaintAdvice.Base64TransformAdvice.class)
              .on(named("encode").or(named("encodeToString")).or(named("decode"))));
    }
  }

  /**
   * {@code java.net.URLDecoder.decode}: percent-decoding re-exposes attacker data and the result
   * inherits the input's source. {@code URLEncoder} is intentionally not hooked (encoding is a
   * sanitiser).
   */
  public static class UrlDecoderTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> typeBuilder,
        net.bytebuddy.description.type.TypeDescription typeDescription,
        ClassLoader classLoader,
        net.bytebuddy.utility.JavaModule module,
        java.security.ProtectionDomain protectionDomain) {
      return typeBuilder.visit(
          Advice.to(TaintAdvice.UrlDecodeAdvice.class).on(named("decode")));
    }
  }

  public static class ArraysTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> tb,
        net.bytebuddy.description.type.TypeDescription td, ClassLoader cl,
        net.bytebuddy.utility.JavaModule m, java.security.ProtectionDomain pd) {
      return tb.visit(
          Advice.to(TaintAdvice.ArraysCopyOfCharAdvice.class)
              .on(named("copyOf").and(takesArguments(char[].class, int.class))));
    }
  }

  /**
   * {@code java.util.regex.Pattern.matcher(CharSequence)}: records which input the matcher was
   * built over, so the replace advice can attribute the result.
   */
  public static class PatternTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> tb,
        net.bytebuddy.description.type.TypeDescription td, ClassLoader cl,
        net.bytebuddy.utility.JavaModule m, java.security.ProtectionDomain pd) {
      return tb.visit(
          Advice.to(TaintAdvice.PatternMatcherAdvice.class)
              .on(named("matcher").and(takesArguments(CharSequence.class))));
    }
  }

  /**
   * {@code java.util.regex.Matcher}'s replace methods: the result is the matcher's input with
   * matches rewritten.
   *
   * <p>This is the hop that loses a flow in every JVM language whose regex API delegates here —
   * Scala's {@code Regex.replaceAllIn} is exactly {@code pattern.matcher(in).replaceAll(repl)} —
   * and in Java's own {@code Pattern.matcher(x).replaceAll(...)}. {@code String.replaceAll} was
   * already hooked, so only the Matcher form was invisible: a value scrubbed through Scala's
   * Regex reached the sink clean.
   */
  public static class MatcherTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> tb,
        net.bytebuddy.description.type.TypeDescription td, ClassLoader cl,
        net.bytebuddy.utility.JavaModule m, java.security.ProtectionDomain pd) {
      return tb.visit(
              Advice.to(TaintAdvice.MatcherReplaceAdvice.class)
                  .on(named("replaceAll").and(ElementMatchers.returns(String.class))))
          .visit(
              Advice.to(TaintAdvice.MatcherReplaceAdvice.class)
                  .on(named("replaceFirst").and(ElementMatchers.returns(String.class))));
    }
  }

  public static class StringBuilderTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> typeBuilder,
        net.bytebuddy.description.type.TypeDescription typeDescription,
        ClassLoader classLoader,
        net.bytebuddy.utility.JavaModule module,
        java.security.ProtectionDomain protectionDomain) {
      return typeBuilder
          .visit(
              Advice.to(TaintAdvice.StringBuilderAppendStringAdvice.class)
                  .on(named("append").and(takesArguments(String.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderAppendCharSequenceAdvice.class)
                  .on(named("append").and(takesArguments(CharSequence.class))))
          // append(StringBuffer) is a distinct overload; a StringBuffer argument would otherwise
          // be appended without the advice seeing it.
          .visit(
              Advice.to(TaintAdvice.StringBuilderAppendCharSequenceAdvice.class)
                  .on(named("append").and(takesArguments(StringBuffer.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderAppendSliceAdvice.class)
                  .on(
                      named("append")
                          .and(takesArguments(CharSequence.class, int.class, int.class))))
          .visit(
              Advice.to(TaintAdvice.CharSequenceContainerConstructorAdvice.class)
                  .on(
                      ElementMatchers.isConstructor()
                          .and(
                              ElementMatchers.takesArgument(0, java.lang.String.class)
                                  .or(ElementMatchers.takesArgument(0, java.lang.CharSequence.class)))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderSubstringAdvice.class)
                  .on(named("substring").and(takesArguments(int.class, int.class))
                      .and(ElementMatchers.returns(String.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderGetCharsAdvice.class)
                  .on(named("getChars").and(
                      takesArguments(int.class, int.class, char[].class, int.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderToStringAdvice.class)
                  .on(named("toString").and(takesArguments(0))))
          // Mutations move text, so the ranges must move with it; a stale range would report a
          // slice that no longer holds the payload.
          .visit(
              Advice.to(TaintAdvice.StringBuilderDeleteAdvice.class)
                  .on(named("delete").and(takesArguments(int.class, int.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderDeleteCharAtAdvice.class)
                  .on(named("deleteCharAt").and(takesArguments(int.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderInsertAdvice.class)
                  .on(named("insert").and(takesArguments(int.class, String.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderInsertCharSequenceAdvice.class)
                  .on(named("insert").and(takesArguments(int.class, CharSequence.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderReplaceAdvice.class)
                  .on(named("replace").and(takesArguments(int.class, int.class, String.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderSetLengthAdvice.class)
                  .on(named("setLength").and(takesArguments(int.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderReverseAdvice.class)
                  .on(named("reverse").and(takesArguments(0))))
          // A builder seeded from a tainted string starts tainted; append(Object) and the char[]
          // overloads cover the values whose text the advice cannot read directly.
          .visit(
              Advice.to(TaintAdvice.StringBuilderAppendObjectAdvice.class)
                  .on(named("append").and(takesArguments(Object.class))))
          // append(char): the per-character rebuild path, reading the char registry charAt filled. R7.
          .visit(
              Advice.to(TaintAdvice.StringBuilderAppendCharAdvice.class)
                  .on(named("append").and(takesArguments(char.class))))
          // append(primitive): the primitive overloads bypass append(Object); a parsed or derived
          // request number rendered into the builder must keep its origin (R8).
          .visit(
              Advice.to(TaintAdvice.StringBuilderAppendPrimitiveAdvice.class)
                  .on(named("append").and(
                      takesArguments(int.class)
                          .or(takesArguments(long.class))
                          .or(takesArguments(float.class))
                          .or(takesArguments(double.class))
                          .or(takesArguments(boolean.class)))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderAppendArrayAdvice.class)
                  .on(named("append").and(takesArguments(char[].class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderAppendArrayRangeAdvice.class)
                  .on(named("append").and(takesArguments(char[].class, int.class, int.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderSetCharAtAdvice.class)
                  .on(named("setCharAt").and(takesArguments(int.class, char.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderInsertObjectAdvice.class)
                  .on(named("insert").and(takesArguments(int.class, Object.class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderInsertArrayAdvice.class)
                  .on(named("insert").and(takesArguments(int.class, char[].class))))
          .visit(
              Advice.to(TaintAdvice.StringBuilderInsertArrayRangeAdvice.class)
                  .on(
                      named("insert")
                          .and(
                              takesArguments(
                                  int.class, char[].class, int.class, int.class))));
    }
  }

  public static class ExecutorTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> typeBuilder,
        net.bytebuddy.description.type.TypeDescription typeDescription,
        ClassLoader classLoader,
        net.bytebuddy.utility.JavaModule module,
        java.security.ProtectionDomain protectionDomain) {
      return typeBuilder
          .visit(
              Advice.to(TaintAdvice.ExecutorExecuteAdvice.class)
                  .on(named("execute").and(takesArguments(Runnable.class))))
          // ForkJoinPool overrides submit() and never routes it through execute(), so the task
          // has to be wrapped at each declared overload.
          .visit(
              Advice.to(TaintAdvice.ForkJoinSubmitCallableAdvice.class)
                  .on(named("submit").and(takesArguments(java.util.concurrent.Callable.class))))
          .visit(
              Advice.to(TaintAdvice.ForkJoinSubmitRunnableAdvice.class)
                  .on(named("submit").and(takesArguments(Runnable.class))))
          .visit(
              Advice.to(TaintAdvice.ForkJoinSubmitRunnableResultAdvice.class)
                  .on(
                      named("submit")
                          .and(takesArguments(Runnable.class, Object.class))));
    }
  }

  public static class ScheduledExecutorTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> typeBuilder,
        net.bytebuddy.description.type.TypeDescription typeDescription,
        ClassLoader classLoader,
        net.bytebuddy.utility.JavaModule module,
        java.security.ProtectionDomain protectionDomain) {
      return typeBuilder
          .visit(
              Advice.to(TaintAdvice.ExecutorExecuteAdvice.class)
                  .on(
                      named("schedule")
                          .and(
                              takesArguments(
                                  Runnable.class,
                                  long.class,
                                  java.util.concurrent.TimeUnit.class))))
          .visit(
              Advice.to(TaintAdvice.ForkJoinSubmitCallableAdvice.class)
                  .on(
                      named("schedule")
                          .and(
                              takesArguments(
                                  java.util.concurrent.Callable.class,
                                  long.class,
                                  java.util.concurrent.TimeUnit.class))));
    }
  }

  /** Wraps the task {@code Thread} is constructed around, the raw-thread counterpart of the executors. */
  public static class ThreadTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> typeBuilder,
        net.bytebuddy.description.type.TypeDescription typeDescription,
        ClassLoader classLoader,
        net.bytebuddy.utility.JavaModule module,
        java.security.ProtectionDomain protectionDomain) {
      // isConstructor().and(takesArguments(Runnable)) matches Thread(Runnable) and
      // Thread(Runnable, String) but not Thread() / Thread(String) / the ThreadGroup forms.
      return typeBuilder.visit(
          Advice.to(TaintAdvice.ThreadRunnableAdvice.class)
              .on(ElementMatchers.isConstructor().and(takesArguments(Runnable.class))));
    }
  }

  public static class ProcessBuilderTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> typeBuilder,
        net.bytebuddy.description.type.TypeDescription typeDescription,
        ClassLoader classLoader,
        net.bytebuddy.utility.JavaModule module,
        java.security.ProtectionDomain protectionDomain) {
      return typeBuilder.visit(
          Advice.to(TaintAdvice.ProcessBuilderStartAdvice.class)
              .on(named("start").and(takesArguments(0))));
    }
  }

  public static class RuntimeTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> typeBuilder,
        net.bytebuddy.description.type.TypeDescription typeDescription,
        ClassLoader classLoader,
        net.bytebuddy.utility.JavaModule module,
        java.security.ProtectionDomain protectionDomain) {
      return typeBuilder.visit(
          Advice.to(TaintAdvice.RuntimeExecAdvice.class).on(named("exec")));
    }
  }

  /**
   * The NIO codec chain: a {@code CharsetEncoder}/{@code CharsetDecoder} turns attacker text into
   * bytes (or the reverse), and the {@code ByteBuffer}/{@code CharBuffer} it answers with is what
   * later writes and reads hand on. The link is recorded on the buffer, not as a character window,
   * because the codec alone decides how many bytes a character became.
   */
  public static class CharsetCodecTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> tb,
        net.bytebuddy.description.type.TypeDescription td, ClassLoader cl,
        net.bytebuddy.utility.JavaModule m, java.security.ProtectionDomain pd) {
      return tb.visit(
          Advice.to(TaintAdvice.CharsetCodecAdvice.class)
              .on(named("encode").or(named("decode")).or(named("encodeToBuffer"))));
    }
  }

  /**
   * The NIO buffer read half: {@code ByteBuffer.get(byte[])} / {@code CharBuffer.get(char[])} hand
   * the buffer's content to the caller's array, and {@code CharBuffer.toString()} renders it.
   */
  public static class BufferTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> tb,
        net.bytebuddy.description.type.TypeDescription td, ClassLoader cl,
        net.bytebuddy.utility.JavaModule m, java.security.ProtectionDomain pd) {
      return tb
          .visit(
              Advice.to(TaintAdvice.BufferGetAdvice.class)
                  .on(named("get").and(takesArguments(byte[].class).or(takesArguments(char[].class)))))
          .visit(
              Advice.to(TaintAdvice.CharBufferToStringAdvice.class)
                  .on(named("toString").and(takesArguments(0))))
          // CharBuffer.wrap(CharSequence) / ByteBuffer.wrap(byte[]): the buffer view stands on the
          // attacker data, so the codec that later consumes it finds an origin on the buffer.
          .visit(Advice.to(TaintAdvice.BufferWrapAdvice.class)
              .on(named("wrap").and(takesArguments(CharSequence.class)
                  .or(takesArguments(byte[].class))
                  .or(takesArguments(char[].class)))));
    }
  }

  /**
   * {@code java.util.Scanner}: a token read from a scanner is a substring of the source it was
   * built over. The read methods are woven (the constructor is a JDK class's and cannot be).
   */
  public static class ScannerTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> tb,
        net.bytebuddy.description.type.TypeDescription td, ClassLoader cl,
        net.bytebuddy.utility.JavaModule m, java.security.ProtectionDomain pd) {
      return tb.visit(Advice.to(TaintAdvice.ScannerReadAdvice.class)
          .on(named("next").or(named("nextLine"))
              .or(named("nextInt")).or(named("nextLong")).or(named("nextDouble"))
              .or(named("nextFloat")).or(named("nextBoolean")).or(named("nextBigInteger"))
              .or(named("nextBigDecimal"))));
    }
  }

  /**
   * {@code java.util.Properties}: a table filled from attacker text holds it, and a read hands it
   * back. The load and get halves are both methods (not constructors), so they weave on the JDK
   * classes that load the table.
   */
  public static class PropertiesTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> tb,
        net.bytebuddy.description.type.TypeDescription td, ClassLoader cl,
        net.bytebuddy.utility.JavaModule m, java.security.ProtectionDomain pd) {
      net.bytebuddy.matcher.ElementMatcher.Junction<net.bytebuddy.description.method.MethodDescription> loadMatch =
          named("load").and(takesArguments(java.io.Reader.class)
              .or(takesArguments(java.io.InputStream.class)));
      return tb
          .visit(Advice.to(TaintAdvice.PropertiesLoadAdvice.class).on(loadMatch))
          .visit(Advice.to(TaintAdvice.PropertiesGetPropertyAdvice.class)
              .on(named("getProperty").and(ElementMatchers.returns(String.class))));
    }
  }

  /** {@code StringReader}/{@code InputStreamReader}/{@code BufferedReader}: readers re-export. */
  public static class ReaderOnlyTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> tb,
        net.bytebuddy.description.type.TypeDescription td, ClassLoader cl,
        net.bytebuddy.utility.JavaModule m, java.security.ProtectionDomain pd) {
      return tb
          .visit(Advice.to(TaintAdvice.ReaderConstructorAdvice.class)
              .on(ElementMatchers.isConstructor()))
          .visit(Advice.to(TaintAdvice.ReaderReadIntoAdvice.class)
              .on(ElementMatchers.named("read")
                  .and(takesArguments(char[].class, int.class, int.class)
                      .or(takesArguments(char[].class)))))
          .visit(Advice.to(TaintAdvice.ReaderReadValueAdvice.class)
              .on(ElementMatchers.named("readLine")
                  .and(takesArguments(0))
                  .or(ElementMatchers.named("read").and(takesArguments(0)))));
    }
  }

  /** {@code StringWriter}/{@code OutputStreamWriter}/{@code BufferedWriter}: writers re-export. */
  public static class WriterOnlyTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> tb,
        net.bytebuddy.description.type.TypeDescription td, ClassLoader cl,
        net.bytebuddy.utility.JavaModule m, java.security.ProtectionDomain pd) {
      return tb
          .visit(Advice.to(TaintAdvice.WriterConstructorAdvice.class)
              .on(ElementMatchers.isConstructor()))
          .visit(Advice.to(TaintAdvice.WriterWriteAdvice.class)
              .on(ElementMatchers.named("write")))
          .visit(Advice.to(TaintAdvice.WriterToStringAdvice.class)
              .on(ElementMatchers.named("toString").and(takesArguments(0))));
    }
  }

  /** {@code ObjectOutputStream}/{@code ObjectInputStream}: the serialized form carries the value. */
  public static class ObjectStreamTransformer implements AgentBuilder.Transformer {
    @Override
    public net.bytebuddy.dynamic.DynamicType.Builder<?> transform(
        net.bytebuddy.dynamic.DynamicType.Builder<?> tb,
        net.bytebuddy.description.type.TypeDescription td, ClassLoader cl,
        net.bytebuddy.utility.JavaModule m, java.security.ProtectionDomain pd) {
      return tb
          // The stream is built on a byte sink (a ByteArrayOutputStream, a file, a socket): the
          // serialized bytes are written *through to that sink*, so the sink has to inherit the
          // value's origin. Without this link the bytes taken from the sink carry only a mark on
          // the ObjectOutputStream, and the round trip through them loses the source label.
          .visit(Advice.to(TaintAdvice.WrapStreamConstructorAdvice.class)
              .on(ElementMatchers.isConstructor()
                  .and(takesArguments(java.io.OutputStream.class))))
          .visit(Advice.to(TaintAdvice.WrapStreamConstructorAdvice.class)
              .on(ElementMatchers.isConstructor()
                  .and(takesArguments(java.io.InputStream.class))))
          .visit(Advice.to(TaintAdvice.ObjectSerializeAdvice.class)
              .on(ElementMatchers.named("writeObject").and(takesArguments(Object.class))
                  .or(ElementMatchers.named("writeUnshared").and(takesArguments(Object.class))))
          )
          .visit(Advice.to(TaintAdvice.ObjectDeserializeAdvice.class)
              .on(ElementMatchers.named("readObject").and(takesArguments(0))
                  .or(ElementMatchers.named("readUnshared").and(takesArguments(0)))));
    }
  }
}
