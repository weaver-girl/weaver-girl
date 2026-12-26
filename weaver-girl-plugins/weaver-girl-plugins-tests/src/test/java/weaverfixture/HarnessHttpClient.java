package weaverfixture;

import java.io.IOException;
import org.apache.http.HttpHost;
import org.apache.http.HttpRequest;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.conn.ClientConnectionManager;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.params.HttpParams;
import org.apache.http.protocol.HttpContext;

/**
 * An Apache HttpClient client that declares {@code execute(HttpUriRequest, HttpContext)} itself.
 *
 * <p>The httpclient plugin matches {@code bySuperClass(CloseableHttpClient)} with
 * {@code methodPattern("execute|doExecute")}. The concrete clients the httpclient jar ships
 * ({@code InternalHttpClient}, {@code MinimalHttpClient}) only declare {@code doExecute}, and the
 * {@code execute} overloads live on the abstract base — so the plugin's {@code execute} half of the
 * pattern never fires on a real client. This fixture declares the overload it wants observed, which
 * keeps the test measuring the plugin's advice rather than the library's method layout.
 */
public class HarnessHttpClient extends CloseableHttpClient {

  @Override
  public CloseableHttpResponse execute(HttpUriRequest request, HttpContext context)
      throws IOException {
    return new HarnessHttpResponse(200, "OK");
  }

  @Override
  protected CloseableHttpResponse doExecute(
      HttpHost target, HttpRequest request, HttpContext context) throws IOException {
    throw new UnsupportedOperationException("the test calls the declared overload");
  }

  @Override
  @Deprecated
  @SuppressWarnings("deprecation")
  public ClientConnectionManager getConnectionManager() {
    throw new UnsupportedOperationException("the fixture has no connection manager");
  }

  @Override
  @Deprecated
  @SuppressWarnings("deprecation")
  public HttpParams getParams() {
    return null;
  }

  @Override
  public void close() throws IOException {
    // nothing to release
  }
}
