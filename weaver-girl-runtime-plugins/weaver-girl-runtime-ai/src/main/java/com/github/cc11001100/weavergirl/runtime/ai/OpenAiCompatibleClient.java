package com.github.cc11001100.weavergirl.runtime.ai;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * A minimal chat client for any OpenAI-compatible {@code /chat/completions} endpoint.
 *
 * <p>Works against the public OpenAI API, Azure-style gateways, local Ollama ({\code /v1/chat/...}),
 * vLLM and similar servers, because they all speak the same request/response JSON shape. It uses
 * {@code java.net.HttpURLConnection} and nothing else: the agent must not pull a JSON or HTTP
 * library into its class loader for a feature many deployments keep off.
 *
 * <p><b>Credentials.</b> The API key is sent only in the {@code Authorization: Bearer} header. It is
 * never put in a log line, a exception message, or a result: a log helper in this class prints
 * only the endpoint's host and the HTTP status, never the request headers or body.
 *
 * @since 1.2.0
 */
final class OpenAiCompatibleClient {

  /** Default request timeout when the config does not set one. */
  static final int DEFAULT_TIMEOUT_MS = 20000;

  private final String endpoint;
  private final String apiKey;
  private final String model;
  private final int timeoutMs;

  OpenAiCompatibleClient(String endpoint, String apiKey, String model, int timeoutMs) {
    this.endpoint = endpoint;
    this.apiKey = apiKey;
    this.model = model;
    this.timeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
  }

  /**
   * Sends one chat completion and returns the assistant message's content.
   *
   * @param system the system prompt (the action vocabulary and its rules)
   * @param user the user instruction
   * @return the model's answer (may be empty, never null)
   * @throws IOException when the endpoint is unreachable or answers a non-2xx status
   */
  String complete(String system, String user) throws IOException {
    String body = requestJson(system, user);
    HttpURLConnection connection = (HttpURLConnection) new URL(endpoint).openConnection();
    try {
      connection.setRequestMethod("POST");
      connection.setConnectTimeout(timeoutMs);
      connection.setReadTimeout(timeoutMs);
      connection.setDoOutput(true);
      connection.setRequestProperty("Content-Type", "application/json");
      if (apiKey != null && !apiKey.isEmpty()) {
        connection.setRequestProperty("Authorization", "Bearer " + apiKey);
      }
      try (OutputStream out = connection.getOutputStream()) {
        out.write(body.getBytes(StandardCharsets.UTF_8));
      }
      int status = connection.getResponseCode();
      if (status < 200 || status >= 300) {
        // Read and discard the error body: it may echo request metadata, and the caller only needs
        // the status. The exception deliberately excludes any header or the key.
        throw new IOException(
            "LLM endpoint " + hostOf(endpoint) + " answered HTTP " + status);
      }
      String response = readAll(connection.getInputStream());
      return extractContent(response);
    } finally {
      connection.disconnect();
    }
  }

  /** Builds the chat-completions request body, escaping the prompt strings as JSON. */
  private String requestJson(String system, String user) {
    StringBuilder json = new StringBuilder();
    json.append("{\"model\":\"").append(escape(model == null ? "" : model)).append("\",");
    json.append("\"temperature\":0,");
    json.append("\"messages\":[");
    json.append("{\"role\":\"system\",\"content\":\"").append(escape(system)).append("\"},");
    json.append("{\"role\":\"user\",\"content\":\"").append(escape(user)).append("\"}");
    json.append("]}");
    return json.toString();
  }

  /**
   * Pulls {@code choices[0].message.content} out of the response without a JSON library.
   *
   * <p>The response shape is fixed for a chat completion, so a targeted scan is safe: find the
   * {@code "content"} key inside the first choice and read its JSON string value. A response that
   * does not carry it (an error object, an unexpected shape) yields an empty string rather than a
   * crash; the caller treats empty as "the model gave nothing usable".
   */
  static String extractContent(String response) {
    if (response == null || response.isEmpty()) {
      return "";
    }
    int choices = response.indexOf("\"choices\"");
    if (choices < 0) {
      return "";
    }
    int content = response.indexOf("\"content\"", choices);
    if (content < 0) {
      return "";
    }
    int colon = response.indexOf(':', content + "\"content\"".length());
    if (colon < 0) {
      return "";
    }
    int quote = response.indexOf('"', colon);
    if (quote < 0) {
      return "";
    }
    return readJsonString(response, quote);
  }

  /** Reads a JSON string value starting at {@code startQuote} (which must be {@code "}). */
  static String readJsonString(String source, int startQuote) {
    StringBuilder out = new StringBuilder();
    int i = startQuote + 1;
    while (i < source.length()) {
      char c = source.charAt(i);
      if (c == '"') {
        return out.toString();
      }
      if (c == '\\' && i + 1 < source.length()) {
        char next = source.charAt(i + 1);
        switch (next) {
          case 'n':
            out.append('\n');
            break;
          case 't':
            out.append('\t');
            break;
          case 'r':
            out.append('\r');
            break;
          case '"':
            out.append('"');
            break;
          case '\\':
            out.append('\\');
            break;
          case '/':
            out.append('/');
            break;
          case 'u':
            if (i + 5 < source.length()) {
              try {
                out.append((char) Integer.parseInt(source.substring(i + 2, i + 6), 16));
                i += 6;
                continue;
              } catch (NumberFormatException notHex) {
                out.append("\\u");
              }
            } else {
              out.append("\\u");
            }
            i += 2;
            continue;
          default:
            out.append(next);
        }
        i += 2;
        continue;
      }
      out.append(c);
      i++;
    }
    return out.toString();
  }

  private static String readAll(InputStream in) throws IOException {
    try (InputStream stream = in) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int read;
      while ((read = stream.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return out.toString("UTF-8");
    }
  }

  /** The endpoint's host, for an error message that never includes the key. */
  private static String hostOf(String endpoint) {
    try {
      return new URL(endpoint).getHost();
    } catch (IOException malformed) {
      return "(the configured endpoint)";
    }
  }

  /** Minimal JSON string escaping for the request body. */
  static String escape(String s) {
    if (s == null) {
      return "";
    }
    StringBuilder out = new StringBuilder(s.length() + 16);
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"':
          out.append("\\\"");
          break;
        case '\\':
          out.append("\\\\");
          break;
        case '\n':
          out.append("\\n");
          break;
        case '\r':
          out.append("\\r");
          break;
        case '\t':
          out.append("\\t");
          break;
        default:
          if (c < 0x20) {
            out.append(String.format("\\u%04x", (int) c));
          } else {
            out.append(c);
          }
      }
    }
    return out.toString();
  }
}
