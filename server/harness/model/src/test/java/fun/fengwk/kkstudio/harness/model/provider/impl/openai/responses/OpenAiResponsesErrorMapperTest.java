package fun.fengwk.kkstudio.harness.model.provider.impl.openai.responses;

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

/** 验证 OpenAI Responses 传输异常与协议错误包的确定性分类和安全固定文案。 */
class OpenAiResponsesErrorMapperTest {

  private static final ObjectMapper OBJECT_MAPPER = JsonMapper.builder().build();

  /** Responses 的认证与专用超限先于 HTTP 状态；非 429/5xx 时 400/422 与 invalid_request 先于正文瞬态信号。 */
  @Test
  void preservesClassificationPrecedence() {
    assertEquals(
        ProviderErrorKind.INVALID_REQUEST,
        OpenAiResponsesErrorMapper.mapTransportException(
                httpStatus(400, "{\"error\":{\"code\":\"rate_limit\"}}"))
            .kind());
    assertEquals(
        ProviderErrorKind.CONTEXT_LIMIT,
        OpenAiResponsesErrorMapper.mapTransportException(
                httpStatus(413, "{\"error\":{\"code\":\"tokens exceeded\"}}"))
            .kind());
    assertEquals(
        ProviderErrorKind.AUTHENTICATION,
        OpenAiResponsesErrorMapper.mapTransportException(
                httpStatus(402, "{\"error\":{\"code\":\"api_key\"}}"))
            .kind());
  }

  /** HTTP 429 与 5xx 带 invalid_request 时按状态归为临时失败，专用语义仍优先。 */
  @Test
  void http429And5xxWithInvalidRequestClassifyByStatus() {
    for (int status : new int[] {429, 503}) {
      ProviderException failure =
          OpenAiResponsesErrorMapper.mapTransportException(
              httpStatus(
                  status,
                  "{\"error\":{\"type\":\"invalid_request\",\"code\":\"invalid_request\"}}"));
      assertEquals(ProviderErrorKind.TRANSIENT, failure.kind());
      assertEquals(Integer.valueOf(status), failure.httpStatus());
    }
    assertEquals(
        ProviderErrorKind.CONTEXT_LIMIT,
        OpenAiResponsesErrorMapper.mapTransportException(
                httpStatus(429, "{\"error\":{\"code\":\"context_length_exceeded\"}}"))
            .kind());
    assertEquals(
        ProviderErrorKind.BILLING,
        OpenAiResponsesErrorMapper.mapTransportException(
                httpStatus(503, "{\"error\":{\"code\":\"insufficient_quota\"}}"))
            .kind());
    assertEquals(
        ProviderErrorKind.AUTHENTICATION,
        OpenAiResponsesErrorMapper.mapTransportException(
                httpStatus(503, "{\"error\":{\"code\":\"api_key\"}}"))
            .kind());
    assertEquals(
        ProviderErrorKind.REQUEST_BODY_LIMIT,
        OpenAiResponsesErrorMapper.mapTransportException(
                httpStatus(503, "{\"error\":{\"code\":\"request_too_large\"}}"))
            .kind());
  }

  /** HTTP 状态元数据必须结构化传播，包含非预期 3xx；非 HTTP 传输失败不得携带状态。 */
  @Test
  void propagatesStructuredHttpStatusMetadata() {
    assertEquals(
        401, OpenAiResponsesErrorMapper.mapTransportException(httpStatus(401, "{}")).httpStatus());
    assertEquals(
        503, OpenAiResponsesErrorMapper.mapTransportException(httpStatus(503, "{}")).httpStatus());
    ProviderException redirect =
        OpenAiResponsesErrorMapper.mapTransportException(httpStatus(301, ""));
    assertEquals(301, redirect.httpStatus());
    assertEquals(
        "HTTP 301: " + OpenAiResponsesErrorMapper.MSG_INVALID_RESPONSE, redirect.getMessage());
    assertNull(
        OpenAiResponsesErrorMapper.mapTransportException(
                new TransportException(TransportErrorKind.IO, "io", 0, null, null, null))
            .httpStatus());
  }

  @Test
  void propagatesExplicitRetryDirective() {
    ProviderException failure =
        OpenAiResponsesErrorMapper.mapTransportException(
            httpStatus(
                503,
                "{\"error\":{\"type\":\"server_error\",\"code\":\"server_error\",\"retryable\":false}}"));
    assertFalse(failure.metadata().retryable());
    assertEquals(503, failure.httpStatus());
    assertEquals("HTTP 503: " + OpenAiResponsesErrorMapper.MSG_TRANSIENT, failure.getMessage());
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

  /** 验证不同 HTTP 状态码在无响应体时按基线规则正确映射并附带状态码后备信息。 */
  @Test
  void test_httpStatusMapping_withoutBody() {
    ProviderException ex401 =
        OpenAiResponsesErrorMapper.mapTransportException(
            new TransportException(TransportErrorKind.HTTP_STATUS, "error", 401, null, null, null));
    assertNotNull(ex401);
    assertEquals(ProviderErrorKind.AUTHENTICATION, ex401.kind());
    assertEquals("HTTP 401: " + OpenAiResponsesErrorMapper.MSG_AUTH, ex401.getMessage());

    ProviderException ex403 =
        OpenAiResponsesErrorMapper.mapTransportException(
            new TransportException(TransportErrorKind.HTTP_STATUS, "error", 403, null, null, null));
    assertNotNull(ex403);
    assertEquals(ProviderErrorKind.AUTHENTICATION, ex403.kind());
    assertEquals("HTTP 403: " + OpenAiResponsesErrorMapper.MSG_AUTH, ex403.getMessage());

    ProviderException ex402 =
        OpenAiResponsesErrorMapper.mapTransportException(
            new TransportException(TransportErrorKind.HTTP_STATUS, "error", 402, null, null, null));
    assertNotNull(ex402);
    assertEquals(ProviderErrorKind.BILLING, ex402.kind());
    assertEquals("HTTP 402: " + OpenAiResponsesErrorMapper.MSG_BILLING, ex402.getMessage());

    ProviderException ex400 =
        OpenAiResponsesErrorMapper.mapTransportException(
            new TransportException(TransportErrorKind.HTTP_STATUS, "error", 400, null, null, null));
    assertNotNull(ex400);
    assertEquals(ProviderErrorKind.INVALID_REQUEST, ex400.kind());
    assertEquals("HTTP 400: " + OpenAiResponsesErrorMapper.MSG_INVALID_REQUEST, ex400.getMessage());

    ProviderException ex429 =
        OpenAiResponsesErrorMapper.mapTransportException(
            new TransportException(TransportErrorKind.HTTP_STATUS, "error", 429, null, null, null));
    assertNotNull(ex429);
    assertEquals(ProviderErrorKind.TRANSIENT, ex429.kind());
    assertEquals("HTTP 429: " + OpenAiResponsesErrorMapper.MSG_TRANSIENT, ex429.getMessage());

    ProviderException ex500 =
        OpenAiResponsesErrorMapper.mapTransportException(
            new TransportException(TransportErrorKind.HTTP_STATUS, "error", 500, null, null, null));
    assertNotNull(ex500);
    assertEquals(ProviderErrorKind.TRANSIENT, ex500.kind());
    assertEquals("HTTP 500: " + OpenAiResponsesErrorMapper.MSG_TRANSIENT, ex500.getMessage());
  }

  /** 验证带有 error code 或 type 的响应体影响分类但不进入固定错误文案。 */
  @Test
  void test_httpStatusMapping_withJsonBody() {
    String overflowJson =
        "{\"error\": {\"type\": \"context_length_exceeded\", \"message\": \"exceeded window\"}}";
    byte[] overflowBody = overflowJson.getBytes(StandardCharsets.UTF_8);
    ProviderException exOverflow =
        OpenAiResponsesErrorMapper.mapTransportException(
            new TransportException(
                TransportErrorKind.HTTP_STATUS, "error", 400, overflowBody, null, null));
    assertNotNull(exOverflow);
    assertEquals(ProviderErrorKind.CONTEXT_LIMIT, exOverflow.kind());
    assertEquals(
        "HTTP 400: " + OpenAiResponsesErrorMapper.MSG_CONTEXT_LIMIT, exOverflow.getMessage());

    String billingJson =
        "{\"error\": {\"code\": \"insufficient_quota\", \"message\": \"quota exceeded\"}}";
    byte[] billingBody = billingJson.getBytes(StandardCharsets.UTF_8);
    ProviderException exBilling =
        OpenAiResponsesErrorMapper.mapTransportException(
            new TransportException(
                TransportErrorKind.HTTP_STATUS, "error", 400, billingBody, null, null));
    assertNotNull(exBilling);
    assertEquals(ProviderErrorKind.BILLING, exBilling.kind());
    assertEquals("HTTP 400: " + OpenAiResponsesErrorMapper.MSG_BILLING, exBilling.getMessage());
  }

  /** 验证 SSE error 与 failed object envelope 分类为固定文案且保留 STREAM stage。 */
  @Test
  void test_mapSseErrorEnvelope() throws Exception {
    String json1 =
        "{\"type\": \"response.failed\", \"response\": {\"error\": {\"code\": \"server_error\", \"detail\": \"cluster down fake-sse-token\", \"request_id\": \"sse-request-private\", \"cf_ray\": \"sse-ray-private\"}}}";
    ProviderException ex1 =
        OpenAiResponsesErrorMapper.mapSseErrorEnvelope(OBJECT_MAPPER.readTree(json1));
    assertNotNull(ex1);
    assertEquals(ProviderErrorKind.TRANSIENT, ex1.kind());
    assertEquals(OpenAiResponsesErrorMapper.MSG_TRANSIENT, ex1.getMessage());
    assertFalse(ex1.getMessage().contains("cluster down"));
    assertFalse(ex1.getMessage().contains("fake-sse-token"));
    assertFalse(ex1.getMessage().contains("sse-request-private"));
    assertFalse(ex1.getMessage().contains("sse-ray-private"));

    String json2 = "{\"type\": \"response.error\", \"error\": {\"code\": \"invalid_api_key\"}}";
    ProviderException ex2 =
        OpenAiResponsesErrorMapper.mapSseErrorEnvelope(OBJECT_MAPPER.readTree(json2));
    assertNotNull(ex2);
    assertEquals(ProviderErrorKind.AUTHENTICATION, ex2.kind());
    assertEquals(OpenAiResponsesErrorMapper.MSG_AUTH, ex2.getMessage());

    String json3 =
        "{\"type\": \"response.failed\", \"response\": {\"error\": {\"message\": \"tokens exceeded\"}}}";
    ProviderException ex3 =
        OpenAiResponsesErrorMapper.mapSseErrorEnvelope(OBJECT_MAPPER.readTree(json3));
    assertNotNull(ex3);
    assertEquals(ProviderErrorKind.CONTEXT_LIMIT, ex3.kind());
    assertEquals(OpenAiResponsesErrorMapper.MSG_CONTEXT_LIMIT, ex3.getMessage());

    String json4 =
        "{\"type\": \"response.failed\", \"response\": {\"error\": {\"code\": \"rate_limit_exceeded\"}}}";
    ProviderException ex4 =
        OpenAiResponsesErrorMapper.mapSseErrorEnvelope(OBJECT_MAPPER.readTree(json4));
    assertNotNull(ex4);
    assertEquals(ProviderErrorKind.TRANSIENT, ex4.kind());
    assertEquals(OpenAiResponsesErrorMapper.MSG_TRANSIENT, ex4.getMessage());
  }

  /** 验证 type=error 的顶层 code 仍决定分类，但 envelope 不进入错误消息。 */
  @Test
  void test_mapTopLevelSseErrorEnvelope() throws Exception {
    String overflow =
        "{\"type\":\"error\",\"code\":\"context_length_exceeded\",\"message\":\"too long\","
            + "\"param\":\"input\",\"sequence_number\":12}";
    ProviderException ex =
        OpenAiResponsesErrorMapper.mapSseErrorEnvelope(OBJECT_MAPPER.readTree(overflow));
    assertEquals(ProviderErrorKind.CONTEXT_LIMIT, ex.kind());
    assertEquals(OpenAiResponsesErrorMapper.MSG_CONTEXT_LIMIT, ex.getMessage());

    String rateLimit =
        "{\"type\":\"error\",\"code\":\"rate_limit_exceeded\",\"message\":\"slow down\","
            + "\"param\":null,\"sequence_number\":13}";
    ProviderException rateLimitEx =
        OpenAiResponsesErrorMapper.mapSseErrorEnvelope(OBJECT_MAPPER.readTree(rateLimit));
    assertEquals(ProviderErrorKind.TRANSIENT, rateLimitEx.kind());
    assertEquals(OpenAiResponsesErrorMapper.MSG_TRANSIENT, rateLimitEx.getMessage());
  }

  /** 验证仅用户取消静默；执行器拒绝与回调失败必须进入脱敏终态。 */
  @Test
  void test_onlyCancellationIsSilent() {
    assertNull(
        OpenAiResponsesErrorMapper.mapTransportException(
            new TransportException(TransportErrorKind.CANCELLED, "cancelled")));
  }

  /** 验证超时与网络 I/O 错误被归类为 TRANSIENT。 */
  @Test
  void test_networkAndTimeoutExceptions() {
    ProviderException exTimeout =
        OpenAiResponsesErrorMapper.mapTransportException(
            new TransportException(TransportErrorKind.TIMEOUT, "timeout"));
    assertEquals(ProviderErrorKind.TRANSIENT, exTimeout.kind());
    assertEquals("OpenAI Responses request timed out", exTimeout.getMessage());

    ProviderException exIo =
        OpenAiResponsesErrorMapper.mapTransportException(
            new TransportException(TransportErrorKind.IO, "connection reset"));
    assertEquals(ProviderErrorKind.TRANSIENT, exIo.kind());
    assertEquals("OpenAI Responses I/O error", exIo.getMessage());
  }

  /** 验证 HTTP 错误只暴露固定文案且不向上游泄漏凭据、内部 transport message 或 cause。 */
  @Test
  void test_errorSanitization() {
    String sensitiveUrl = "https://user:secret@api.openai.com/v1/responses?key=fake-secret123";
    byte[] upstreamBody =
        ("{\"error\": {\"message\": \"failed at "
                + sensitiveUrl
                + "\", \"type\": \"server_error\"}}")
            .getBytes(StandardCharsets.UTF_8);

    TransportException ex =
        new TransportException(
            TransportErrorKind.HTTP_STATUS,
            "detailed internal transport error",
            500,
            upstreamBody,
            null,
            new RuntimeException("secret internal cause"));

    ProviderException pe = OpenAiResponsesErrorMapper.mapTransportException(ex);
    assertNotNull(pe);
    assertEquals(ProviderErrorKind.TRANSIENT, pe.kind());
    assertEquals("HTTP 500: " + OpenAiResponsesErrorMapper.MSG_TRANSIENT, pe.getMessage());
    assertFalse(pe.getMessage().contains("fake-secret123"));
    assertFalse(pe.getMessage().contains("api.openai.com"));
    assertFalse(pe.getMessage().contains("detailed internal transport error"));
    assertNull(pe.getCause());
  }

  /** 验证各 HTTP 状态码与异常类型边缘分支覆盖。 */
  @Test
  void test_statusAndEnvelopeEdgeCases() throws Exception {
    assertEquals(
        ProviderErrorKind.TRANSIENT, OpenAiResponsesErrorMapper.mapTransportException(null).kind());

    assertEquals(
        ProviderErrorKind.INVALID_RESPONSE,
        OpenAiResponsesErrorMapper.mapTransportException(
                new TransportException(TransportErrorKind.INVALID_RESPONSE, "bad resp"))
            .kind());

    assertEquals(
        ProviderErrorKind.INVALID_RESPONSE,
        OpenAiResponsesErrorMapper.mapSseErrorEnvelope(null).kind());
    ProviderException nullEnvelope = OpenAiResponsesErrorMapper.mapSseErrorEnvelope(null);
    assertEquals(OpenAiResponsesErrorMapper.MSG_INVALID_RESPONSE, nullEnvelope.getMessage());

    // 非对象 envelope 使用统一安全文案并归类为 INVALID_RESPONSE
    ProviderException exArray =
        OpenAiResponsesErrorMapper.mapSseErrorEnvelope(
            OBJECT_MAPPER.readTree("[\"not_object\",\"fake-sse-token\"]"));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, exArray.kind());
    assertEquals(OpenAiResponsesErrorMapper.MSG_INVALID_RESPONSE, exArray.getMessage());
    assertFalse(exArray.getMessage().contains("fake-sse-token"));

    assertEquals(
        ProviderErrorKind.BILLING,
        OpenAiResponsesErrorMapper.mapSseErrorEnvelope(
                OBJECT_MAPPER.readTree("{\"type\":\"quota_exceeded\"}"))
            .kind());

    assertEquals(
        ProviderErrorKind.INVALID_REQUEST,
        OpenAiResponsesErrorMapper.mapSseErrorEnvelope(
                OBJECT_MAPPER.readTree("{\"code\":\"invalid_request_error\"}"))
            .kind());

    // 402 billing
    assertEquals(
        ProviderErrorKind.BILLING,
        OpenAiResponsesErrorMapper.mapTransportException(
                new TransportException(
                    TransportErrorKind.HTTP_STATUS, "err", 402, null, null, null))
            .kind());

    // 413 request body limit
    assertEquals(
        ProviderErrorKind.REQUEST_BODY_LIMIT,
        OpenAiResponsesErrorMapper.mapTransportException(
                new TransportException(
                    TransportErrorKind.HTTP_STATUS, "err", 413, null, null, null))
            .kind());

    // 422 invalid request
    assertEquals(
        ProviderErrorKind.INVALID_REQUEST,
        OpenAiResponsesErrorMapper.mapTransportException(
                new TransportException(
                    TransportErrorKind.HTTP_STATUS, "err", 422, null, null, null))
            .kind());

    // 404 invalid request
    assertEquals(
        ProviderErrorKind.INVALID_REQUEST,
        OpenAiResponsesErrorMapper.mapTransportException(
                new TransportException(
                    TransportErrorKind.HTTP_STATUS, "err", 404, null, null, null))
            .kind());

    // 503 transient
    assertEquals(
        ProviderErrorKind.TRANSIENT,
        OpenAiResponsesErrorMapper.mapTransportException(
                new TransportException(
                    TransportErrorKind.HTTP_STATUS, "err", 503, null, null, null))
            .kind());

    // body with code or type directly
    byte[] directCodeBody = "{\"code\": \"billing_not_active\"}".getBytes(StandardCharsets.UTF_8);
    assertEquals(
        ProviderErrorKind.BILLING,
        OpenAiResponsesErrorMapper.mapTransportException(
                new TransportException(
                    TransportErrorKind.HTTP_STATUS, "err", 400, directCodeBody, null, null))
            .kind());

    byte[] directTypeBody = "{\"type\": \"tokens exceeded\"}".getBytes(StandardCharsets.UTF_8);
    assertEquals(
        ProviderErrorKind.CONTEXT_LIMIT,
        OpenAiResponsesErrorMapper.mapTransportException(
                new TransportException(
                    TransportErrorKind.HTTP_STATUS, "err", 400, directTypeBody, null, null))
            .kind());

    byte[] errorTypeBody =
        "{\"error\": {\"type\": \"tokens exceeded\"}}".getBytes(StandardCharsets.UTF_8);
    assertEquals(
        ProviderErrorKind.CONTEXT_LIMIT,
        OpenAiResponsesErrorMapper.mapTransportException(
                new TransportException(
                    TransportErrorKind.HTTP_STATUS, "err", 400, errorTypeBody, null, null))
            .kind());

    byte[] malformedBody = "{invalid-json".getBytes(StandardCharsets.UTF_8);
    ProviderException peMalformed =
        OpenAiResponsesErrorMapper.mapTransportException(
            new TransportException(
                TransportErrorKind.HTTP_STATUS, "err", 400, malformedBody, null, null));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, peMalformed.kind());
    assertEquals(
        "HTTP 400: " + OpenAiResponsesErrorMapper.MSG_INVALID_REQUEST, peMalformed.getMessage());

    // 状态码 600
    ProviderException pe600 =
        OpenAiResponsesErrorMapper.mapTransportException(
            new TransportException(TransportErrorKind.HTTP_STATUS, "err", 600, null, null, null));
    assertEquals(ProviderErrorKind.TRANSIENT, pe600.kind());
    assertEquals(OpenAiResponsesErrorMapper.MSG_TRANSIENT, pe600.getMessage());
    assertNull(pe600.httpStatus());

    // 状态码 200 在合法 HTTP 范围内，仍出现在固定错误文案与结构化元数据中。
    ProviderException pe200 =
        OpenAiResponsesErrorMapper.mapTransportException(
            new TransportException(TransportErrorKind.HTTP_STATUS, "err", 200, null, null, null));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, pe200.kind());
    assertEquals(200, pe200.httpStatus());
    assertEquals(
        "HTTP 200: " + OpenAiResponsesErrorMapper.MSG_INVALID_RESPONSE, pe200.getMessage());
  }

  @Test
  @DisplayName("错误正文空白、非 JSON、截断与 Unicode 均不回显")
  void test_exactBodyWhitespaceAndTruncation() {
    String whitespaceBody = "\n\t  {\"error\":\"something\"}  \n";
    TransportException exWhitespace =
        new TransportException(
            TransportErrorKind.HTTP_STATUS,
            "err",
            400,
            whitespaceBody.getBytes(StandardCharsets.UTF_8),
            null,
            null);
    ProviderException peWhitespace = OpenAiResponsesErrorMapper.mapTransportException(exWhitespace);
    assertEquals(
        "HTTP 400: " + OpenAiResponsesErrorMapper.MSG_INVALID_REQUEST, peWhitespace.getMessage());

    String unicodeBody = "系统错误：服务过载\nDetail: 详细原因 \uD83D\uDD25\nTrace: abc-123";
    TransportException exUnicode =
        new TransportException(
            TransportErrorKind.HTTP_STATUS,
            "err",
            503,
            unicodeBody.getBytes(StandardCharsets.UTF_8),
            null,
            null);
    ProviderException peUnicode = OpenAiResponsesErrorMapper.mapTransportException(exUnicode);
    assertEquals(ProviderErrorKind.TRANSIENT, peUnicode.kind());
    assertEquals("HTTP 503: " + OpenAiResponsesErrorMapper.MSG_TRANSIENT, peUnicode.getMessage());

    byte[] truncatedBytes = "partial responses error...".getBytes(StandardCharsets.UTF_8);
    TransportException exTruncated =
        new TransportException(
            TransportErrorKind.HTTP_STATUS, "err", 500, truncatedBytes, null, null);
    ProviderException peTruncated = OpenAiResponsesErrorMapper.mapTransportException(exTruncated);
    assertEquals("HTTP 500: " + OpenAiResponsesErrorMapper.MSG_TRANSIENT, peTruncated.getMessage());
  }
}
