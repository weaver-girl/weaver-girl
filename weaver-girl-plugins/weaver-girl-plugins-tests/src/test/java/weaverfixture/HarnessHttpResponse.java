package weaverfixture;

import java.io.Closeable;
import org.apache.http.HttpVersion;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.message.BasicHttpResponse;

/** A response carrying a real status line, so the httpclient plugin can read the status code. */
public class HarnessHttpResponse extends BasicHttpResponse implements CloseableHttpResponse {

  /** Builds a response with the given status code. */
  public HarnessHttpResponse(int statusCode, String reasonPhrase) {
    super(HttpVersion.HTTP_1_1, statusCode, reasonPhrase);
  }

  @Override
  public void close() throws java.io.IOException {
    // nothing to release
  }

  /** Compile-time proof that the interface really extends {@link Closeable}. */
  static final Class<?> CLOSEABLE = Closeable.class;
}
