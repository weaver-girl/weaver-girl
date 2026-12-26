import com.github.cc11001100.weavergirl.api.taint.Taint;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * A fixed matrix of taint facts for classes the JVM defines before the agent's advice exists.
 *
 * <p>This runs as a separate JVM under the real {@code -javaagent}. It is a subprocess rather than
 * an in-process test because the fact it records is about bytecode history: whether a class that
 * was already defined when the agent installed got the second builder's advice. A shared surefire
 * fork cannot reproduce that ordering, and its one-shot install may already have run elsewhere.
 *
 * <p>Every line is {@code CASE <id> TAINTED|CLEAN}; the expectations live in the test.
 */
public final class TaintSweepProbe {

  private static final String SOURCE = "http.parameter:q";

  private TaintSweepProbe() {}

  public static void main(String[] args) throws Exception {
    Taint.openScope();
    String raw = new String("abc123");
    Taint.tag(raw, SOURCE);

    // String.codePoints()/chars() build an IntPipeline the JVM defined at startup, long before the
    // agent ran. Without the retransform sweep its toArray() advice never goes in.
    int[] codePoints = raw.codePoints().toArray();
    report("codepoints-toarray", codePoints);
    report("codepoints-ctor", new String(codePoints, 0, codePoints.length));
    report("chars-toarray", raw.chars().toArray());

    // ByteArrayInputStream: its constructor link works (that class was swept by the first
    // builder's rawHooked list), but the read half had no advice at all until it was added here.
    byte[] bytes = raw.getBytes("UTF-8");
    ByteArrayInputStream windowed = new ByteArrayInputStream(bytes);
    byte[] window = new byte[bytes.length];
    windowed.read(window, 0, window.length);
    report("bais-read", window);

    byte[] whole = new byte[bytes.length];
    new ByteArrayInputStream(bytes).read(whole);
    report("bais-read-array", whole);

    // The attack-surface shape of a compressed body: the bytes arrive compressed, so the mark is
    // on the compressed array and only the read-back side is under test. The output streams stay
    // unwoven on purpose (a rewritten GZIPOutputStream constructor makes the JIT miscompile
    // Deflater.init, which crashes the JVM).
    report("gzip-readback", gunzip(taggedCompressed()));

    Taint.closeScope();
  }

  private static byte[] taggedCompressed() throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    GZIPOutputStream gzip = new GZIPOutputStream(out);
    gzip.write("abc123".getBytes("UTF-8"));
    gzip.close();
    byte[] compressed = out.toByteArray();
    Taint.tag(compressed, "http.parameter:body");
    return compressed;
  }

  private static byte[] gunzip(byte[] compressed) throws Exception {
    InputStream in = new GZIPInputStream(new ByteArrayInputStream(compressed));
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buffer = new byte[512];
    int read;
    while ((read = in.read(buffer)) > 0) {
      out.write(buffer, 0, read);
    }
    return out.toByteArray();
  }

  private static void report(String id, Object value) {
    System.out.println("CASE " + id + " " + (Taint.isTainted(value) ? "TAINTED" : "CLEAN"));
  }
}
