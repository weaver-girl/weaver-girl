package weaverfixture;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;

/**
 * A loopback HTTP server for the HTTP-client plugins, bound to {@code 127.0.0.1} on a port the
 * kernel picks.
 *
 * <p>The tests that weave {@code okhttp3.RealCall} and Vert.x's {@code HttpClientRequestImpl} need
 * a call that actually gets on the wire and gets an answer; a mocked response would never enter
 * the woven bytecode. The server answers every path with a fixed two-byte 200 so the assertions
 * can name the status code and the body size, and it is stopped by {@link #close()}.
 *
 * <p>It is a JVM-local address only. Binding to {@code 0.0.0.0} or a fixed port would open the
 * test JVM to anything else on the machine (and make parallel runs collide), so the socket asks
 * for port {@code 0} and the address is never announced anywhere.
 */
public final class HarnessOkHttpLoopback implements AutoCloseable {

  private static final String BODY = "ok";

  private final HttpServer server;
  private final URI root;

  private HarnessOkHttpLoopback(HttpServer server, URI root) {
    this.server = server;
    this.root = root;
  }

  /** Starts a new loopback server; the caller owns it and must close it. */
  public static HarnessOkHttpLoopback start() {
    try {
      HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/", new Answer());
      server.start();
      int port = server.getAddress().getPort();
      return new HarnessOkHttpLoopback(
          server, URI.create("http://127.0.0.1:" + port + "/"));
    } catch (IOException failure) {
      throw new IllegalStateException("cannot start the loopback HTTP server", failure);
    }
  }

  /** The root URL this server answers on. */
  public URI root() {
    return root;
  }

  @Override
  public void close() {
    server.stop(0);
  }

  private static final class Answer implements HttpHandler {
    @Override
    public void handle(HttpExchange exchange) throws IOException {
      byte[] body = BODY.getBytes("UTF-8");
      try {
        exchange.sendResponseHeaders(200, body.length);
        OutputStream stream = exchange.getResponseBody();
        stream.write(body);
        stream.close();
      } finally {
        exchange.close();
      }
    }
  }
}
