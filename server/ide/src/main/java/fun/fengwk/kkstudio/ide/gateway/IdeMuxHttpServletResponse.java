package fun.fengwk.kkstudio.ide.gateway;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.nio.charset.Charset;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Streams the local callback response over Mux after writing its bounded typed status/headers. */
final class IdeMuxHttpServletResponse extends HttpServletResponseWrapper {
  private final DataOutputStream output;
  private final Map<String, List<String>> headers = new LinkedHashMap<>();
  private int status = SC_OK;
  private boolean committed;
  private boolean streamObtained;
  private boolean writerObtained;
  private String characterEncoding;
  private ServletOutputStream servletOutput;
  private PrintWriter writer;

  IdeMuxHttpServletResponse(DataOutputStream output) {
    super(emptyResponse());
    this.output = output;
  }

  private static HttpServletResponse emptyResponse() {
    return (HttpServletResponse)
        Proxy.newProxyInstance(
            HttpServletResponse.class.getClassLoader(),
            new Class<?>[] {HttpServletResponse.class},
            (proxy, method, args) -> {
              Class<?> type = method.getReturnType();
              if (type == boolean.class) {
                return false;
              }
              if (type == int.class) {
                return 0;
              }
              if (type == long.class) {
                return 0L;
              }
              return null;
            });
  }

  @Override
  public void setStatus(int value) {
    if (!committed) {
      status = value;
    }
  }

  @Override
  public int getStatus() {
    return status;
  }

  @Override
  public void addHeader(String name, String value) {
    if (!committed && value != null) {
      List<String> values = findValues(name);
      if (values.isEmpty()) {
        values = new ArrayList<>();
        headers.put(name, values);
      }
      values.add(value);
    }
  }

  @Override
  public void setHeader(String name, String value) {
    if (!committed) {
      removeHeader(name);
      if (value != null) {
        headers.put(name, new ArrayList<>(List.of(value)));
      }
    }
  }

  @Override
  public String getHeader(String name) {
    List<String> values = findValues(name);
    return values.isEmpty() ? null : values.getFirst();
  }

  @Override
  public List<String> getHeaders(String name) {
    return List.copyOf(findValues(name));
  }

  @Override
  public Collection<String> getHeaderNames() {
    return List.copyOf(headers.keySet());
  }

  @Override
  public boolean containsHeader(String name) {
    return !findValues(name).isEmpty();
  }

  @Override
  public void addIntHeader(String name, int value) {
    addHeader(name, Integer.toString(value));
  }

  @Override
  public void setIntHeader(String name, int value) {
    setHeader(name, Integer.toString(value));
  }

  @Override
  public void addDateHeader(String name, long value) {
    addHeader(name, httpDate(value));
  }

  @Override
  public void setDateHeader(String name, long value) {
    setHeader(name, httpDate(value));
  }

  private static String httpDate(long value) {
    return DateTimeFormatter.RFC_1123_DATE_TIME.format(
        Instant.ofEpochMilli(value).atZone(ZoneOffset.UTC));
  }

  @Override
  public void setContentType(String contentType) {
    if (contentType == null) {
      removeHeader("Content-Type");
      return;
    }
    setHeader("Content-Type", contentType);
    if (!writerObtained) {
      for (String parameter : contentType.split(";")) {
        String part = parameter.trim();
        if (part.toLowerCase(Locale.ROOT).startsWith("charset=")) {
          setCharacterEncoding(part.substring("charset=".length()).replace("\"", ""));
        }
      }
    }
  }

  @Override
  public String getContentType() {
    return getHeader("Content-Type");
  }

  @Override
  public void setCharacterEncoding(String encoding) {
    if (!committed && !writerObtained && encoding != null) {
      characterEncoding = encoding;
    }
  }

  @Override
  public String getCharacterEncoding() {
    return characterEncoding == null ? "ISO-8859-1" : characterEncoding;
  }

  @Override
  public void setContentLength(int length) {
    // Response bodies are streamed and their length is not known at header-commit time.
  }

  @Override
  public void setContentLengthLong(long length) {
    // Response bodies are streamed and their length is not known at header-commit time.
  }

  @Override
  public void addCookie(Cookie cookie) {
    StringBuilder value = new StringBuilder(cookie.getName()).append('=').append(cookie.getValue());
    if (cookie.getPath() != null) {
      value.append("; Path=").append(cookie.getPath());
    }
    if (cookie.getMaxAge() >= 0) {
      value.append("; Max-Age=").append(cookie.getMaxAge());
    }
    if (cookie.getSecure()) {
      value.append("; Secure");
    }
    if (cookie.isHttpOnly()) {
      value.append("; HttpOnly");
    }
    addHeader("Set-Cookie", value.toString());
  }

  @Override
  public void sendError(int code) throws IOException {
    setStatus(code);
    flushBuffer();
  }

  @Override
  public void sendError(int code, String message) throws IOException {
    sendError(code);
  }

  @Override
  public void sendRedirect(String location) throws IOException {
    setStatus(SC_FOUND);
    setHeader("Location", location);
    flushBuffer();
  }

  @Override
  public ServletOutputStream getOutputStream() {
    if (writerObtained) {
      throw new IllegalStateException("getWriter() has already been called");
    }
    streamObtained = true;
    return outputStream();
  }

  private ServletOutputStream outputStream() {
    if (servletOutput == null) {
      servletOutput =
          new ServletOutputStream() {
            @Override
            public boolean isReady() {
              return true;
            }

            @Override
            public void setWriteListener(WriteListener listener) {
              throw new UnsupportedOperationException("Async servlet writes are not supported");
            }

            @Override
            public void write(int value) throws IOException {
              commitMetadata();
              output.write(value);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
              commitMetadata();
              output.write(bytes, offset, length);
            }

            @Override
            public void flush() throws IOException {
              commitMetadata();
              output.flush();
            }
          };
    }
    return servletOutput;
  }

  @Override
  public PrintWriter getWriter() throws IOException {
    if (streamObtained) {
      throw new IllegalStateException("getOutputStream() has already been called");
    }
    writerObtained = true;
    if (writer == null) {
      writer =
          new PrintWriter(
              new OutputStreamWriter(outputStream(), Charset.forName(getCharacterEncoding())));
    }
    return writer;
  }

  @Override
  public boolean isCommitted() {
    return committed;
  }

  @Override
  public void flushBuffer() throws IOException {
    if (writer != null) {
      writer.flush();
      if (writer.checkError()) {
        throw new IOException("Failed to write IDE HTTP response body");
      }
    }
    commitMetadata();
    output.flush();
  }

  @Override
  public void resetBuffer() {
    if (committed) {
      throw new IllegalStateException("Response has been committed");
    }
  }

  @Override
  public void reset() {
    if (committed) {
      throw new IllegalStateException("Response has been committed");
    }
    status = SC_OK;
    headers.clear();
  }

  void finish() throws IOException {
    if (writer != null) {
      writer.flush();
      if (writer.checkError()) {
        throw new IOException("Failed to write IDE HTTP response body");
      }
    }
    commitMetadata();
    output.close();
  }

  private List<String> findValues(String name) {
    for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
      if (entry.getKey().equalsIgnoreCase(name)) {
        return entry.getValue();
      }
    }
    return List.of();
  }

  private void removeHeader(String name) {
    headers.keySet().removeIf(key -> key.equalsIgnoreCase(name));
  }

  private void commitMetadata() throws IOException {
    if (!committed) {
      committed = true;
      Map<String, List<String>> safe = new LinkedHashMap<>();
      headers.forEach(
          (name, values) -> {
            if (IdeDataHeaderPolicy.isValidHeaderName(name)
                && !IdeDataHeaderPolicy.isHopByHop(name)
                && !"content-length".equals(name.toLowerCase(Locale.ROOT))) {
              safe.put(name, List.copyOf(values));
            }
          });
      IdeMuxHttpProtocol.writeResponse(output, status, safe);
    }
  }
}
