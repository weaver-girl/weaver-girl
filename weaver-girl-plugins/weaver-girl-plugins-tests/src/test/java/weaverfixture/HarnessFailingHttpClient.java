package weaverfixture;

import java.io.IOException;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.protocol.HttpContext;

/**
 * A client whose {@code execute} always throws, for the plugin's {@code onException} path.
 *
 * <p>It must be its own class rather than an inline subclass of {@link HarnessHttpClient}: the
 * fixture namespace is outside {@code com.github.cc11001100.weavergirl.*}, and the default
 * {@code ignoreAgentClasses} filter would exclude a fixture declared inside the test package from
 * being woven at all.
 */
public class HarnessFailingHttpClient extends HarnessHttpClient {

  @Override
  public CloseableHttpResponse execute(HttpUriRequest request, HttpContext context)
      throws IOException {
    throw new IOException("the harness endpoint is down");
  }
}
