package fun.fengwk.kkstudio.harness.model.provider.impl.anthropic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.TransportErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.TransportException;

import java.nio.charset.StandardCharsets;

/** 测试意图：验证 AnthropicErrorMapper 错误分类及固定安全错误文案。 */
class AnthropicErrorMapperTest {

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();

  /** 原生认证、上下文和请求大小信号按既定顺序覆盖冲突状态码。 */
  @Test
  void preservesClassificationPrecedence() {
    assertMappedStatus(429, "{\"error\":{\"type\":\"auth\"}}", ProviderErrorKind.AUTHENTICATION);
    assertMappedStatus(
        413, "{\"error\":{\"type\":\"context_overflow\"}}", ProviderErrorKind.CONTEXT_LIMIT);
    assertMappedStatus(
        503, "{\"error\":{\"type\":\"request_too_large\"}}", ProviderErrorKind.REQUEST_BODY_LIMIT);
  }

  /** HTTP 状态元数据必须结构化传播，包含非预期 3xx；非 HTTP 传输失败不得携带状态。 */
  @Test
  void propagatesStructuredHttpStatusMetadata() {
    assertEquals(
        401, AnthropicErrorMapper.mapTransportException(httpStatus(401, "{}")).httpStatus());
    assertEquals(
        503, AnthropicErrorMapper.mapTransportException(httpStatus(503, "{}")).httpStatus());
    assertEquals(301, AnthropicErrorMapper.mapTransportException(httpStatus(301, "")).httpStatus());
    assertNull(
        AnthropicErrorMapper.mapTransportException(
                new TransportException(TransportErrorKind.IO, "io", 0, null, null, null))
            .httpStatus());
  }

  @Test
  void propagatesExplicitRetryDirective() {
    ProviderException failure =
        AnthropicErrorMapper.mapTransportException(
            httpStatus(
                503,
                "{\"error\":{\"type\":\"api_error\",\"code\":\"server_error\",\"retryable\":false}}"));
    assertFalse(failure.metadata().retryable());
    assertEquals(503, failure.httpStatus());
  }

  private static TransportException httpStatus(int status, String body) {
    return new TransportException(
        TransportErrorKind.HTTP_STATUS,
        "status",
        status,
        body.getBytes(StandardCharsets.UTF_8),
        null,
        null);
  }

  @Test
  void mapsOnlyCancelledToNull() {
    TransportException cancelled =
        new TransportException(TransportErrorKind.CANCELLED, "cancelled by user");
    assertNull(AnthropicErrorMapper.mapTransportException(cancelled));
  }

  @Test
  void mapsTransportKindsToTransientOrInvalidResponse() {
    TransportException timeout = new TransportException(TransportErrorKind.TIMEOUT, "timeout");
    ProviderException exTimeout = AnthropicErrorMapper.mapTransportException(timeout);
    assertEquals(ProviderErrorKind.TRANSIENT, exTimeout.kind());
    assertEquals("Anthropic request timed out", exTimeout.getMessage());

    TransportException io = new TransportException(TransportErrorKind.IO, "connection reset");
    ProviderException exIo = AnthropicErrorMapper.mapTransportException(io);
    assertEquals(ProviderErrorKind.TRANSIENT, exIo.kind());
    assertEquals("Anthropic I/O error", exIo.getMessage());

    TransportException invalidResp =
        new TransportException(TransportErrorKind.INVALID_RESPONSE, "malformed utf8");
    ProviderException exInvalidResp = AnthropicErrorMapper.mapTransportException(invalidResp);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, exInvalidResp.kind());
    assertEquals(AnthropicErrorMapper.MSG_INVALID_RESPONSE, exInvalidResp.getMessage());
  }

  @Test
  void mapsHttpStatusAndErrorEnvelopesDeterministically() {
    // 401 / 403 / auth
    assertMappedStatus(
        401,
        "{\"error\":{\"type\":\"authentication_error\",\"message\":\"secret_key\"}}",
        ProviderErrorKind.AUTHENTICATION);
    assertMappedStatus(
        403, "{\"error\":{\"type\":\"permission_error\"}}", ProviderErrorKind.AUTHENTICATION);

    // 402 / billing
    assertMappedStatus(402, "{\"error\":{\"type\":\"billing_error\"}}", ProviderErrorKind.BILLING);

    // 413 / request_too_large -> REQUEST_BODY_LIMIT
    assertMappedStatus(
        413, "{\"error\":{\"type\":\"request_too_large\"}}", ProviderErrorKind.REQUEST_BODY_LIMIT);

    // context overflow -> CONTEXT_LIMIT
    assertMappedStatus(
        400,
        "{\"error\":{\"type\":\"model_context_window_exceeded\"}}",
        ProviderErrorKind.CONTEXT_LIMIT);

    // 429 / overloaded / 5xx
    assertMappedStatus(
        429, "{\"error\":{\"type\":\"rate_limit_error\"}}", ProviderErrorKind.TRANSIENT);
    assertMappedStatus(500, "{\"error\":{\"type\":\"api_error\"}}", ProviderErrorKind.TRANSIENT);
    assertMappedStatus(
        529, "{\"error\":{\"type\":\"overloaded_error\"}}", ProviderErrorKind.TRANSIENT);

    // 400 / 404 / other 4xx
    assertMappedStatus(
        400, "{\"error\":{\"type\":\"invalid_request_error\"}}", ProviderErrorKind.INVALID_REQUEST);
    assertMappedStatus(
        404, "{\"error\":{\"type\":\"not_found_error\"}}", ProviderErrorKind.INVALID_REQUEST);
  }

  @Test
  void usesFixedHttpMessageAndNeverLeaksCredentialsOrCause() {
    String rawBody =
        "{\"error\":{\"type\":\"authentication_error\",\"code\":\"fake-code\",\"request_id\":\"fake-request-id\",\"cf_ray\":\"fake-cf-ray\",\"message\":\"fake-key-123456789\"}}";
    TransportException ex =
        new TransportException(
            TransportErrorKind.HTTP_STATUS,
            "internal raw message with sensitive info",
            401,
            rawBody.getBytes(StandardCharsets.UTF_8),
            null,
            new RuntimeException("secret cause"));

    ProviderException mapped = AnthropicErrorMapper.mapTransportException(ex);
    assertNotNull(mapped);
    assertEquals(ProviderErrorKind.AUTHENTICATION, mapped.kind());
    assertEquals("HTTP 401: " + AnthropicErrorMapper.MSG_AUTH, mapped.getMessage());
    assertNull(
        mapped.getCause(), "cause must be null to prevent sensitive stack or exception leaks");
    assertFalse(mapped.getMessage().contains("fake-key-123456789"));
    assertFalse(mapped.getMessage().contains("fake-code"));
    assertFalse(mapped.getMessage().contains("fake-request-id"));
    assertFalse(mapped.getMessage().contains("fake-cf-ray"));
    assertFalse(mapped.getMessage().contains("internal raw message"));
  }

  @Test
  void handlesNullAndMalformedExceptionsGracefully() {
    ProviderException nullEx = AnthropicErrorMapper.mapTransportException(null);
    assertEquals(ProviderErrorKind.TRANSIENT, nullEx.kind());
    assertEquals(AnthropicErrorMapper.MSG_TRANSIENT, nullEx.getMessage());

    // HTTP 状态带损坏的非 JSON body
    TransportException malformedBody =
        new TransportException(
            TransportErrorKind.HTTP_STATUS,
            "status",
            503,
            "not json".getBytes(StandardCharsets.UTF_8),
            null,
            null);
    ProviderException ex503 = AnthropicErrorMapper.mapTransportException(malformedBody);
    assertEquals(ProviderErrorKind.TRANSIENT, ex503.kind());
    assertEquals("HTTP 503: " + AnthropicErrorMapper.MSG_TRANSIENT, ex503.getMessage());
    assertFalse(ex503.getMessage().contains("not json"));

    // HTTP 状态带 null body 回退
    TransportException nullBody =
        new TransportException(TransportErrorKind.HTTP_STATUS, "status", 400, null, null, null);
    ProviderException ex400 = AnthropicErrorMapper.mapTransportException(nullBody);
    assertEquals(ProviderErrorKind.INVALID_REQUEST, ex400.kind());
    assertEquals("HTTP 400: " + AnthropicErrorMapper.MSG_INVALID_REQUEST, ex400.getMessage());

    // 未知 HTTP 状态 (如 200 出现在异常中且无 body)
    TransportException weirdStatus =
        new TransportException(TransportErrorKind.HTTP_STATUS, "status", 200, null, null, null);
    ProviderException exWeird = AnthropicErrorMapper.mapTransportException(weirdStatus);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, exWeird.kind());
    assertEquals("HTTP 200: " + AnthropicErrorMapper.MSG_INVALID_RESPONSE, exWeird.getMessage());
  }

  @Test
  void mapsSseErrorEnvelopeToFixedMessages() throws Exception {
    assertNull(AnthropicErrorMapper.mapTransportException(null).getCause());

    ProviderException exNull = AnthropicErrorMapper.mapSseErrorEnvelope(null);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, exNull.kind());
    assertEquals(AnthropicErrorMapper.MSG_INVALID_RESPONSE, exNull.getMessage());
    assertSafeSseMetadata(exNull);

    ProviderException exArray =
        AnthropicErrorMapper.mapSseErrorEnvelope(MAPPER.readTree("[\"fake-sse-credential\"]"));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, exArray.kind());
    assertEquals(AnthropicErrorMapper.MSG_INVALID_RESPONSE, exArray.getMessage());
    assertSafeSseMetadata(exArray);
    assertFalse(exArray.getMessage().contains("fake-sse-credential"));

    var topTypeNode =
        MAPPER.readTree(
            "{\"type\":\"rate_limit_error\",\"code\":\"fake-code\",\"request_id\":\"fake-request-id\",\"cf_ray\":\"fake-cf-ray\",\"message\":\"fake-sse-credential\"}");
    ProviderException exTopType = AnthropicErrorMapper.mapSseErrorEnvelope(topTypeNode);
    assertEquals(ProviderErrorKind.TRANSIENT, exTopType.kind());
    assertEquals(AnthropicErrorMapper.MSG_TRANSIENT, exTopType.getMessage());
    assertSafeSseMetadata(exTopType);
    assertFalse(exTopType.getMessage().contains("fake-sse-credential"));

    var nestedNode =
        MAPPER.readTree(
            "{\"error\":{\"type\":\"authentication_error\",\"code\":\"fake-code\",\"request_id\":\"fake-request-id\",\"cf_ray\":\"fake-cf-ray\",\"message\":\"fake-sse-credential\"}}");
    ProviderException exNested = AnthropicErrorMapper.mapSseErrorEnvelope(nestedNode);
    assertEquals(ProviderErrorKind.AUTHENTICATION, exNested.kind());
    assertEquals(AnthropicErrorMapper.MSG_AUTH, exNested.getMessage());
    assertSafeSseMetadata(exNested);
    assertFalse(exNested.getMessage().contains("fake-sse-credential"));

    var unknownNode =
        MAPPER.readTree(
            "{\"error\":{\"type\":\"some_bizarre_error\",\"message\":\"fake-sse-credential\"}}");
    ProviderException exUnknown = AnthropicErrorMapper.mapSseErrorEnvelope(unknownNode);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, exUnknown.kind());
    assertEquals(AnthropicErrorMapper.MSG_INVALID_RESPONSE, exUnknown.getMessage());
    assertSafeSseMetadata(exUnknown);
    assertFalse(exUnknown.getMessage().contains("fake-sse-credential"));
  }

  private static void assertSafeSseMetadata(ProviderException failure) {
    assertNull(failure.httpStatus());
    assertNull(failure.metadata().retryable());
    assertNull(failure.metadata().retryAfterMillis());
  }

  @Test
  void preservesNestedSseRetryVetoWithoutHttpStatus() {
    ProviderException failure =
        AnthropicErrorMapper.mapSseErrorEnvelope(
            MAPPER.readTree("{\"error\":{\"type\":\"rate_limit_error\",\"retryable\":false}}"));
    assertEquals(ProviderErrorKind.TRANSIENT, failure.kind());
    assertNull(failure.httpStatus());
    assertEquals(Boolean.FALSE, failure.metadata().retryable());
    assertNull(failure.metadata().retryAfterMillis());
  }

  @Test
  @DisplayName("HTTP 错误消息固定且不包含空白、Unicode 或截断正文")
  void testWhitespaceUnicodeAndTruncation() {
    String whitespaceBody = "  \n\t  {\"error\":{\"type\":\"invalid_request_error\"}}  \n";
    TransportException exWhitespace =
        new TransportException(
            TransportErrorKind.HTTP_STATUS,
            "status",
            400,
            whitespaceBody.getBytes(StandardCharsets.UTF_8),
            null,
            null);
    ProviderException peWhitespace = AnthropicErrorMapper.mapTransportException(exWhitespace);
    assertEquals(
        "HTTP 400: " + AnthropicErrorMapper.MSG_INVALID_REQUEST, peWhitespace.getMessage());
    assertFalse(peWhitespace.getMessage().contains(whitespaceBody));

    String unicodeBody = "Anthropic 错误：\n类型：服务过载 \uD83D\uDEA8\n提示：请稍后再试";
    TransportException exUnicode =
        new TransportException(
            TransportErrorKind.HTTP_STATUS,
            "status",
            529,
            unicodeBody.getBytes(StandardCharsets.UTF_8),
            null,
            null);
    ProviderException peUnicode = AnthropicErrorMapper.mapTransportException(exUnicode);
    assertEquals(ProviderErrorKind.TRANSIENT, peUnicode.kind());
    assertEquals("HTTP 529: " + AnthropicErrorMapper.MSG_TRANSIENT, peUnicode.getMessage());
    assertFalse(peUnicode.getMessage().contains("服务过载"));

    byte[] partialBytes =
        "{\"type\":\"error\",\"error\":{\"type\":\"api_err...".getBytes(StandardCharsets.UTF_8);
    TransportException exTruncated =
        new TransportException(
            TransportErrorKind.HTTP_STATUS, "status", 500, partialBytes, null, null);
    ProviderException peTruncated = AnthropicErrorMapper.mapTransportException(exTruncated);
    assertEquals("HTTP 500: " + AnthropicErrorMapper.MSG_TRANSIENT, peTruncated.getMessage());
    assertFalse(peTruncated.getMessage().contains("api_err"));
  }

  private static void assertMappedStatus(int status, String body, ProviderErrorKind expectedKind) {
    TransportException ex =
        new TransportException(
            TransportErrorKind.HTTP_STATUS,
            "status error",
            status,
            body.getBytes(StandardCharsets.UTF_8),
            null,
            null);
    ProviderException mapped = AnthropicErrorMapper.mapTransportException(ex);
    assertNotNull(mapped);
    assertEquals(expectedKind, mapped.kind());
    assertEquals("HTTP " + status + ": " + fixedMessage(expectedKind), mapped.getMessage());
    assertFalse(mapped.getMessage().contains(body));
  }

  private static String fixedMessage(ProviderErrorKind kind) {
    return switch (kind) {
      case AUTHENTICATION -> AnthropicErrorMapper.MSG_AUTH;
      case BILLING -> AnthropicErrorMapper.MSG_BILLING;
      case CONTEXT_LIMIT -> AnthropicErrorMapper.MSG_CONTEXT_LIMIT;
      case REQUEST_BODY_LIMIT -> AnthropicErrorMapper.MSG_REQUEST_BODY_LIMIT;
      case INVALID_REQUEST -> AnthropicErrorMapper.MSG_INVALID_REQUEST;
      case TRANSIENT -> AnthropicErrorMapper.MSG_TRANSIENT;
      case INVALID_RESPONSE -> AnthropicErrorMapper.MSG_INVALID_RESPONSE;
      default -> throw new AssertionError("Unexpected Anthropic error kind: " + kind);
    };
  }
}
