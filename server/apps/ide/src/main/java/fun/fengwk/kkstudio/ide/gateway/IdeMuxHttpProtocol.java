package fun.fengwk.kkstudio.ide.gateway;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.view.IdeGatewayConstants;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Typed, bounded metadata carried in Mux OPEN parameters and the response stream prefix. */
final class IdeMuxHttpProtocol {
  static final int MAX_METADATA_BYTES = 12 * 1024;
  private static final int MAX_HEADERS = 64;
  private static final int MAX_HEADER_VALUES = 16;
  private static final int MAX_TEXT_BYTES = 4096;
  private static final int VERSION = 2;
  private static final Set<String> DENIED_REQUEST_HEADERS =
      Set.of(
          "host",
          "content-length",
          "expect",
          "origin",
          "referer",
          "authorization",
          "proxy-authorization",
          "forwarded",
          "proxy-connection");

  record Request(
      EnvironmentId environmentId,
      UUID viewId,
      String method,
      String pathAndQuery,
      String scheme,
      String host,
      int port,
      String origin,
      Map<String, List<String>> headers) {}

  record Response(int status, Map<String, List<String>> headers) {}

  private IdeMuxHttpProtocol() {}

  static byte[] encodeRequest(Request request) throws IOException {
    validateRequest(request);
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bytes)) {
      out.writeByte(VERSION);
      writeText(out, request.environmentId().toString());
      writeText(out, request.viewId().toString());
      writeText(out, request.method());
      writeText(out, request.pathAndQuery());
      writeText(out, request.scheme());
      writeText(out, request.host());
      out.writeInt(request.port());
      out.writeBoolean(request.origin() != null);
      if (request.origin() != null) {
        writeText(out, request.origin());
      }
      writeHeaders(out, request.headers());
    }
    return bounded(bytes.toByteArray());
  }

  static Request decodeRequest(byte[] bytes) throws IOException {
    try (DataInputStream in = input(bytes)) {
      requireVersion(in);
      EnvironmentId env = EnvironmentId.parse(readText(in));
      UUID view = UUID.fromString(readText(in));
      String method = readText(in);
      String path = readText(in);
      String scheme = readText(in);
      String host = readText(in);
      int port = in.readInt();
      String origin = in.readBoolean() ? readText(in) : null;
      Map<String, List<String>> headers = readHeaders(in);
      requireEnd(in);
      Request request = new Request(env, view, method, path, scheme, host, port, origin, headers);
      validateRequest(request);
      return request;
    } catch (IllegalArgumentException error) {
      throw new IOException("Invalid IDE HTTP request metadata", error);
    }
  }

  static void writeResponse(DataOutputStream out, int status, Map<String, List<String>> headers)
      throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (DataOutputStream metadata = new DataOutputStream(bytes)) {
      metadata.writeByte(VERSION);
      metadata.writeInt(status);
      writeHeaders(metadata, headers);
    }
    byte[] encoded = bounded(bytes.toByteArray());
    out.writeInt(encoded.length);
    out.write(encoded);
    out.flush();
  }

  static Response readResponse(DataInputStream in) throws IOException {
    int length = in.readInt();
    if (length < 5 || length > MAX_METADATA_BYTES) {
      throw new IOException("Invalid IDE HTTP response metadata length");
    }
    byte[] bytes = in.readNBytes(length);
    if (bytes.length != length) {
      throw new IOException("Truncated IDE HTTP response metadata");
    }
    try (DataInputStream metadata = input(bytes)) {
      requireVersion(metadata);
      int status = metadata.readInt();
      Map<String, List<String>> headers = readHeaders(metadata);
      requireEnd(metadata);
      if (status < 100 || status > 599) {
        throw new IOException("Invalid IDE HTTP response status");
      }
      return new Response(status, headers);
    }
  }

  private static DataInputStream input(byte[] bytes) throws IOException {
    if (bytes.length > MAX_METADATA_BYTES) {
      throw new IOException("IDE HTTP metadata exceeds limit");
    }
    return new DataInputStream(new ByteArrayInputStream(bytes));
  }

  private static byte[] bounded(byte[] bytes) throws IOException {
    if (bytes.length > MAX_METADATA_BYTES) {
      throw new IOException("IDE HTTP metadata exceeds limit");
    }
    return bytes;
  }

  private static void validateRequest(Request request) throws IOException {
    if (request == null
        || request.environmentId() == null
        || request.viewId() == null
        || request.method() == null
        || !request.method().matches("[A-Z]{1,16}")
        || !IdeDataPaths.isSafeViewPath(request.pathAndQuery())
        || URI.create(request.pathAndQuery()).getRawFragment() != null
        || (!"http".equals(request.scheme()) && !"https".equals(request.scheme()))
        || request.host() == null
        || !request.host().matches("[A-Za-z0-9.:-]{1,253}")
        || request.port() < 1
        || request.port() > 65535
        || (request.origin() != null
            && !IdeDataHeaderPolicy.isValidHeaderValue(request.origin()))) {
      throw new IOException("Invalid IDE HTTP request metadata");
    }
    validateRequestHeaders(request.headers());
  }

  private static void validateRequestHeaders(Map<String, List<String>> headers) throws IOException {
    if (headers == null) {
      throw new IOException("Missing IDE HTTP request headers");
    }
    Set<String> seen = new HashSet<>();
    for (String name : headers.keySet()) {
      String lower = name.toLowerCase(Locale.ROOT);
      if (!seen.add(lower)) {
        throw new IOException("Duplicate IDE HTTP request header");
      }
      if ("cookie".equals(lower)) {
        List<String> values = headers.get(name);
        String prefix = IdeGatewayConstants.SESSION_COOKIE_NAME + "=";
        if (values == null
            || values.size() != 1
            || values.getFirst() == null
            || !values.getFirst().startsWith(prefix)
            || values.getFirst().indexOf(';') >= 0) {
          throw new IOException("Invalid IDE session cookie metadata");
        }
      } else if (IdeDataHeaderPolicy.isHopByHop(lower)
          || DENIED_REQUEST_HEADERS.contains(lower)
          || lower.startsWith("x-kk-cluster-")
          || lower.startsWith("x-kk-origin-")
          || lower.startsWith("x-forwarded-")
          || lower.startsWith("sec-websocket-")) {
        throw new IOException("Unsafe IDE HTTP request metadata header");
      }
      List<String> values = headers.get(name);
      if (values == null || values.isEmpty()) {
        throw new IOException("Missing IDE HTTP request header value");
      }
      for (String value : values) {
        if (!IdeDataHeaderPolicy.isValidHeaderValue(value)) {
          throw new IOException("Invalid IDE HTTP request header value");
        }
      }
    }
  }

  private static void writeHeaders(DataOutputStream out, Map<String, List<String>> headers)
      throws IOException {
    if (headers.size() > MAX_HEADERS) {
      throw new IOException("Too many IDE HTTP headers");
    }
    out.writeShort(headers.size());
    for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
      if (!IdeDataHeaderPolicy.isValidHeaderName(entry.getKey())
          || entry.getValue().size() > MAX_HEADER_VALUES) {
        throw new IOException("Invalid IDE HTTP headers");
      }
      writeText(out, entry.getKey());
      out.writeByte(entry.getValue().size());
      for (String value : entry.getValue()) {
        if (!IdeDataHeaderPolicy.isValidHeaderValue(value)) {
          throw new IOException("Invalid IDE HTTP header value");
        }
        writeText(out, value);
      }
    }
  }

  private static Map<String, List<String>> readHeaders(DataInputStream in) throws IOException {
    int count = in.readUnsignedShort();
    if (count > MAX_HEADERS) {
      throw new IOException("Too many IDE HTTP headers");
    }
    Map<String, List<String>> headers = new LinkedHashMap<>();
    for (int index = 0; index < count; index++) {
      String name = readText(in);
      int values = in.readUnsignedByte();
      if (!IdeDataHeaderPolicy.isValidHeaderName(name)
          || values < 1
          || values > MAX_HEADER_VALUES) {
        throw new IOException("Invalid IDE HTTP headers");
      }
      List<String> list = new ArrayList<>(values);
      for (int value = 0; value < values; value++) {
        String item = readText(in);
        if (!IdeDataHeaderPolicy.isValidHeaderValue(item)) {
          throw new IOException("Invalid IDE HTTP header value");
        }
        list.add(item);
      }
      if (headers.putIfAbsent(name, List.copyOf(list)) != null) {
        throw new IOException("Duplicate IDE HTTP header");
      }
    }
    return Map.copyOf(headers);
  }

  private static void writeText(DataOutputStream out, String value) throws IOException {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    if (bytes.length > MAX_TEXT_BYTES) {
      throw new IOException("IDE HTTP metadata field exceeds limit");
    }
    out.writeShort(bytes.length);
    out.write(bytes);
  }

  private static String readText(DataInputStream in) throws IOException {
    int length = in.readUnsignedShort();
    if (length > MAX_TEXT_BYTES) {
      throw new IOException("IDE HTTP metadata field exceeds limit");
    }
    byte[] bytes = in.readNBytes(length);
    if (bytes.length != length) {
      throw new IOException("Truncated IDE HTTP metadata");
    }
    return new String(bytes, StandardCharsets.UTF_8);
  }

  private static void requireVersion(DataInputStream in) throws IOException {
    if (in.readUnsignedByte() != VERSION) {
      throw new IOException("Unsupported IDE HTTP metadata version");
    }
  }

  private static void requireEnd(DataInputStream in) throws IOException {
    if (in.read() != -1) {
      throw new IOException("Trailing IDE HTTP metadata");
    }
  }
}
