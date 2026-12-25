package fun.fengwk.kkstudio.harness.model.provider.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.model.ModelFailureMetadata;
import fun.fengwk.kkstudio.harness.model.ModelFailureMetadata.TransportStage;
import fun.fengwk.kkstudio.harness.model.provider.OutboundProxyConflictException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.TransportErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.TransportException;

import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/** 锁定 HTTP 和 SSE 共用的失败输出边界，以及有限元数据的重试语义。 */
class ProviderErrorHelperTest {

  private static final ProviderErrorHelper.FallbackMessages MESSAGES =
      new ProviderErrorHelper.FallbackMessages(
          "auth", "billing", "context", "body_limit", "invalid_req", "transient", "invalid_resp");

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(
      strings = {
        "   \n\t  ",
        "<html>fake-upstream-credential</html>",
        "{\"error\":\"fake-upstream-credential\"",
        "{\"error\":\"fake-upstream-credential\"}"
      })
  @DisplayName("HTTP 文案与正文内容及截断标记无关")
  void httpMessageDoesNotDependOnBody(String body) {
    byte[] bytes = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
    for (boolean truncated : new boolean[] {false, true}) {
      ProviderException error =
          mapTransport(
              new TransportException(
                  TransportErrorKind.HTTP_STATUS, "safe", 503, bytes, null, null));
      assertEquals(ProviderErrorKind.TRANSIENT, error.kind());
      assertEquals(503, error.httpStatus());
      assertEquals("HTTP 503: transient", error.getMessage());
      assertFalse(error.getMessage().contains("fake-upstream-credential"));
      assertEquals(TransportStage.BEFORE_HEADERS, error.metadata().transportStage());
    }
  }

  @Test
  @DisplayName("classifyHttpStatus: 状态码分类覆盖所有区间")
  void testClassifyHttpStatus() {
    assertEquals(ProviderErrorKind.AUTHENTICATION, ProviderErrorHelper.classifyHttpStatus(401));
    assertEquals(ProviderErrorKind.AUTHENTICATION, ProviderErrorHelper.classifyHttpStatus(403));
    assertEquals(ProviderErrorKind.BILLING, ProviderErrorHelper.classifyHttpStatus(402));
    assertEquals(ProviderErrorKind.REQUEST_BODY_LIMIT, ProviderErrorHelper.classifyHttpStatus(413));
    // Request Timeout 不是请求参数错误。
    assertEquals(ProviderErrorKind.TRANSIENT, ProviderErrorHelper.classifyHttpStatus(408));
    assertEquals(ProviderErrorKind.TRANSIENT, ProviderErrorHelper.classifyHttpStatus(429));
    assertEquals(ProviderErrorKind.TRANSIENT, ProviderErrorHelper.classifyHttpStatus(500));
    assertEquals(ProviderErrorKind.TRANSIENT, ProviderErrorHelper.classifyHttpStatus(503));
    assertEquals(ProviderErrorKind.TRANSIENT, ProviderErrorHelper.classifyHttpStatus(599));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, ProviderErrorHelper.classifyHttpStatus(400));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, ProviderErrorHelper.classifyHttpStatus(404));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, ProviderErrorHelper.classifyHttpStatus(422));
    assertEquals(ProviderErrorKind.TRANSIENT, ProviderErrorHelper.classifyHttpStatus(600));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ProviderErrorHelper.classifyHttpStatus(200));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ProviderErrorHelper.classifyHttpStatus(301));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, ProviderErrorHelper.classifyHttpStatus(0));
  }

  @Test
  @DisplayName("FallbackMessages: 各类别使用本地固定文案")
  void testFallbackMessages() {
    assertEquals("auth", MESSAGES.fallbackForKind(ProviderErrorKind.AUTHENTICATION));
    assertEquals("billing", MESSAGES.fallbackForKind(ProviderErrorKind.BILLING));
    assertEquals("context", MESSAGES.fallbackForKind(ProviderErrorKind.CONTEXT_LIMIT));
    assertEquals("body_limit", MESSAGES.fallbackForKind(ProviderErrorKind.REQUEST_BODY_LIMIT));
    assertEquals("body_limit", MESSAGES.fallbackForKind(ProviderErrorKind.MEDIA_LIMIT));
    assertEquals("invalid_req", MESSAGES.fallbackForKind(ProviderErrorKind.INVALID_REQUEST));
    assertEquals("transient", MESSAGES.fallbackForKind(ProviderErrorKind.TRANSIENT));
    // 代理冲突使用专用诊断，不使用厂商的瞬态错误文案。
    assertEquals(
        OutboundProxyConflictException.DIAGNOSTIC,
        MESSAGES.fallbackForKind(ProviderErrorKind.OUTBOUND_PROXY_CONFLICT));
    assertEquals("invalid_resp", MESSAGES.fallbackForKind(ProviderErrorKind.INVALID_RESPONSE));
    assertEquals("invalid_resp", MESSAGES.fallbackForKind(ProviderErrorKind.CANCELLED));
    assertEquals("invalid_resp", MESSAGES.fallbackForKind(ProviderErrorKind.NO_AVAILABLE_MODEL));
  }

  @Test
  @DisplayName("mapTransportException: 传输异常映射骨架覆盖所有分支")
  void testMapTransportException() {
    ProviderException exNull = mapTransport(null);
    assertEquals(ProviderErrorKind.TRANSIENT, exNull.kind());
    assertEquals("transient", exNull.getMessage());

    assertNull(mapTransport(new TransportException(TransportErrorKind.CANCELLED, "c")));

    ProviderException exTimeout =
        mapTransport(new TransportException(TransportErrorKind.TIMEOUT, "t"));
    assertEquals(ProviderErrorKind.TRANSIENT, exTimeout.kind());
    assertEquals("TestProvider request timed out", exTimeout.getMessage());
    assertEquals(TransportStage.STREAM, exTimeout.metadata().transportStage());

    ProviderException exIo = mapTransport(new TransportException(TransportErrorKind.IO, "io"));
    assertEquals(ProviderErrorKind.TRANSIENT, exIo.kind());
    assertEquals("TestProvider I/O error", exIo.getMessage());

    ProviderException exInv =
        mapTransport(new TransportException(TransportErrorKind.INVALID_RESPONSE, "inv"));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, exInv.kind());
    assertEquals("invalid_resp", exInv.getMessage());

    ProviderException exHttp =
        mapTransport(
            new TransportException(TransportErrorKind.HTTP_STATUS, "err", 401, null, null, null));
    assertEquals(ProviderErrorKind.AUTHENTICATION, exHttp.kind());
    assertEquals("HTTP 401: auth", exHttp.getMessage());
    assertEquals(401, exHttp.httpStatus());
  }

  @Test
  @DisplayName("代理冲突保留专用诊断和传输阶段")
  void outboundProxyConflictRetainsDiagnosticAndMetadata() {
    // 请求尚未发送，错误不携带 HTTP 状态或重试提示。
    ProviderException error =
        mapTransport(
            new TransportException(
                TransportErrorKind.OUTBOUND_PROXY_CONFLICT,
                "transport message",
                0,
                null,
                null,
                null,
                TransportStage.BEFORE_HEADERS));
    assertEquals(ProviderErrorKind.OUTBOUND_PROXY_CONFLICT, error.kind());
    assertEquals(OutboundProxyConflictException.DIAGNOSTIC, error.getMessage());
    assertNull(error.httpStatus());
    assertEquals(
        new ModelFailureMetadata(null, null, null, null, null, null, TransportStage.BEFORE_HEADERS),
        error.metadata());
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"null", "123", "\"fake-sse-credential\"", "[\"fake-sse-credential\"]"})
  @DisplayName("SSE 空节点和非对象使用同一 INVALID_RESPONSE，且不读取状态或分类信号")
  void nonObjectSseUsesFixedMessage(String json) {
    JsonNode node =
        json == null || json.isEmpty() ? null : JsonMapper.builder().build().readTree(json);
    ProviderException error =
        ProviderErrorHelper.mapSseErrorEnvelope(
            node, ignored -> ProviderErrorKind.TRANSIENT, ignored -> 429, MESSAGES);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, error.kind());
    assertEquals("invalid_resp", error.getMessage());
    assertFalse(error.getMessage().contains("fake-sse-credential"));
    assertNull(error.httpStatus());
    assertEquals(TransportStage.STREAM, error.metadata().transportStage());
  }

  @Test
  @DisplayName("HTTP 仅交付数字 Retry-After、布尔重试指令与原传输阶段")
  void httpOmitsHeadersAndBodyText() {
    byte[] body =
        """
        {"error":{"code":"server_error","retryable":false,"retry":true,"message":"fake-upstream-credential","request_id":"req-body","cf_ray":"ray-body"}}
        """
            .getBytes(StandardCharsets.UTF_8);
    TransportException transport =
        new TransportException(
            TransportErrorKind.HTTP_STATUS,
            "safe",
            503,
            body,
            Map.of(
                "Retry-After",
                List.of("120"),
                "X-Request-Id",
                List.of("req-header"),
                "CF-Ray",
                List.of("ray-header"),
                "Authorization",
                List.of("fake-header-credential")),
            null,
            TransportStage.STREAM);
    ProviderException error = mapTransport(transport);
    assertEquals(ProviderErrorKind.TRANSIENT, error.kind());
    assertEquals(503, error.httpStatus());
    assertEquals("HTTP 503: transient", error.getMessage());
    assertFalse(error.getMessage().contains("fake-upstream-credential"));
    assertNull(error.providerErrorCode());
    assertEquals(
        new ModelFailureMetadata(null, null, false, 120_000L, null, null, TransportStage.STREAM),
        error.metadata());
  }

  @Test
  @DisplayName("未来的 Retry-After HTTP 日期转换为剩余毫秒")
  void futureRetryAfterDateProducesDelay() {
    // 为 HTTP 日期的秒级精度及测试执行耗时留出余量。
    Long delay = retryAfterMillis(httpDate(ZonedDateTime.now(ZoneOffset.UTC).plusMinutes(10)));
    assertNotNull(delay);
    assertTrue(delay >= 480_000L && delay <= 600_000L, () -> "Unexpected retry delay: " + delay);
  }

  @Test
  @DisplayName("过去的 Retry-After HTTP 日期钳制为零")
  void pastRetryAfterDateClampsToZero() {
    // 已过期的重试提示表示无需等待，而不是缺少提示。
    assertEquals(0L, retryAfterMillis(httpDate(ZonedDateTime.now(ZoneOffset.UTC).minusHours(2))));
  }

  @Test
  @DisplayName("超过一小时的 Retry-After HTTP 日期钳制为一小时")
  void distantRetryAfterDateClampsToOneHour() {
    // 使用远离上限的时间，验证结果不随执行耗时变化。
    assertEquals(
        3_600_000L, retryAfterMillis(httpDate(ZonedDateTime.now(ZoneOffset.UTC).plusHours(2))));
  }

  @Test
  @DisplayName("无效 Retry-After 不产生重试提示")
  void malformedRetryAfterProducesNoHint() {
    // 无法解析的响应头不会被当作立即重试的提示。
    assertNull(retryAfterMillis("not an HTTP date"));
  }

  @Test
  @DisplayName("SSE 保留 retry 别名和 terminal 重试否决，不输出 envelope 文本字段")
  void sseTerminalOverridesRetryWithoutEchoingEnvelope() {
    JsonNode envelope =
        JsonMapper.builder()
            .build()
            .readTree(
                """
        {"response":{"error":{"type":"upstream_error","retry":true,"message":"fake-sse-credential","requestId":"req-sse","cfRay":"ray-sse"}}}
        """);
    ProviderException retry =
        ProviderErrorHelper.mapSseErrorEnvelope(
            envelope, ignored -> ProviderErrorKind.TRANSIENT, MESSAGES);
    assertEquals(ProviderErrorKind.TRANSIENT, retry.kind());
    assertEquals("transient", retry.getMessage());
    assertNull(retry.httpStatus());
    assertNull(retry.providerErrorCode());
    assertEquals(
        new ModelFailureMetadata(null, null, true, null, null, null, TransportStage.STREAM),
        retry.metadata());

    JsonNode terminal =
        JsonMapper.builder()
            .build()
            .readTree(
                """
        {"error":{"code":"server_error","retryable":true,"terminal":true,"message":"fake-sse-credential","request_id":"req-sse","cf_ray":"ray-sse"}}
        """);
    ProviderException error =
        ProviderErrorHelper.mapSseErrorEnvelope(
            terminal, ignored -> ProviderErrorKind.TRANSIENT, ignored -> 429, MESSAGES);
    assertEquals(ProviderErrorKind.TRANSIENT, error.kind());
    assertEquals(429, error.httpStatus());
    assertEquals("HTTP 429: transient", error.getMessage());
    assertFalse(error.getMessage().contains("fake-sse-credential"));
    assertNull(error.providerErrorCode());
    assertEquals(
        new ModelFailureMetadata(null, null, false, null, null, null, TransportStage.STREAM),
        error.metadata());
  }

  @Test
  @DisplayName("withIdentity bounds external provider and model names before strict construction")
  void withIdentityBoundsExternalNames() {
    ModelFailureMetadata metadata =
        new ModelFailureMetadata(null, null, null, null, null, null, null)
            .withIdentity("provider\r\nname", "m".repeat(300));
    assertEquals("providername", metadata.provider());
    assertEquals(256, metadata.model().length());
  }

  /** 错误正文中的超范围数字与普通畸形 JSON 一样按无 JSON 事实分类。 */
  @Test
  void outOfRangeErrorBodyClassifiesLikeMalformedJson() {
    ProviderException malformed =
        mapTransport(
            new TransportException(
                TransportErrorKind.HTTP_STATUS,
                "safe",
                503,
                "{\"retryable\":".getBytes(StandardCharsets.UTF_8),
                null,
                null));
    for (String literal : new String[] {"1e99999999999", "-1e-99999999999"}) {
      String body = "{\"retryable\":" + literal + "}";
      ProviderException error =
          mapTransport(
              new TransportException(
                  TransportErrorKind.HTTP_STATUS,
                  "safe",
                  503,
                  body.getBytes(StandardCharsets.UTF_8),
                  null,
                  null));
      assertEquals(malformed.getClass(), error.getClass());
      assertEquals(malformed.kind(), error.kind());
      assertEquals(malformed.getMessage(), error.getMessage());
      assertEquals(malformed.metadata(), error.metadata());
    }
  }

  private static String httpDate(ZonedDateTime date) {
    return DateTimeFormatter.RFC_1123_DATE_TIME.format(date);
  }

  private static Long retryAfterMillis(String header) {
    ProviderException error =
        mapTransport(
            new TransportException(
                TransportErrorKind.HTTP_STATUS,
                "safe",
                503,
                null,
                Map.of("Retry-After", List.of(header)),
                null));
    assertEquals(ProviderErrorKind.TRANSIENT, error.kind());
    assertEquals(503, error.httpStatus());
    assertEquals("HTTP 503: transient", error.getMessage());
    assertEquals(TransportStage.BEFORE_HEADERS, error.metadata().transportStage());
    return error.metadata().retryAfterMillis();
  }

  private static ProviderException mapTransport(TransportException transport) {
    return ProviderErrorHelper.mapTransportException(
        transport,
        "TestProvider",
        exception -> ProviderErrorHelper.classifyHttpStatus(exception.statusCode()),
        MESSAGES);
  }
}
