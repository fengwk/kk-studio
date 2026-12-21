package fun.fengwk.kkstudio.harness.model.provider.impl.gemini;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.model.ModelFailureMetadata;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.TransportErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.TransportException;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Gemini 错误分类、固定错误文案与上游敏感信息隔离测试。 */
class GeminiErrorMapperTest {

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();

  /** Gemini 的瞬态信号先于无效请求，600+ 只在没有更高优先级信号时拒绝。 */
  @Test
  void preservesClassificationPrecedence() {
    assertEquals(
        ProviderErrorKind.REQUEST_BODY_LIMIT,
        httpError(413, "{\"error\":{\"status\":\"RESOURCE_EXHAUSTED\"}}").kind());
    assertEquals(
        ProviderErrorKind.TRANSIENT,
        httpError(600, "{\"error\":{\"status\":\"INTERNAL\"}}").kind());
    assertEquals(
        ProviderErrorKind.INVALID_REQUEST,
        httpError(600, "{\"error\":{\"status\":\"INVALID_ARGUMENT\"}}").kind());
  }

  /** HTTP 状态元数据必须结构化传播，包含非预期 3xx；非 HTTP 传输失败不得携带状态。 */
  @Test
  void propagatesStructuredHttpStatusMetadata() {
    assertEquals(401, GeminiErrorMapper.mapTransportException(httpStatus(401, "{}")).httpStatus());
    assertEquals(503, GeminiErrorMapper.mapTransportException(httpStatus(503, "{}")).httpStatus());
    assertEquals(301, GeminiErrorMapper.mapTransportException(httpStatus(301, "")).httpStatus());
    assertEquals(503, httpError(503, "{}").httpStatus());
    assertEquals(301, httpError(301, "").httpStatus());
    assertNull(
        GeminiErrorMapper.mapTransportException(
                new TransportException(TransportErrorKind.IO, "io", 0, null, null, null))
            .httpStatus());
  }

  @Test
  void usesGeminiStatusAsLastProviderCodeFallback() {
    ProviderException http =
        httpError(503, "{\"error\":{\"code\":503,\"status\":\"UNAVAILABLE\",\"retryable\":false}}");
    assertEquals(ProviderErrorKind.TRANSIENT, http.kind());
    assertEquals(503, http.httpStatus());
    assertNull(http.providerErrorCode());
    assertFalse(http.metadata().retryable());

    ObjectNode event = MAPPER.createObjectNode();
    event.putObject("error").put("code", 503).put("status", "UNAVAILABLE").put("retryable", false);
    ProviderException sse = GeminiErrorMapper.mapSseErrorEnvelope(event);
    assertEquals(ProviderErrorKind.TRANSIENT, sse.kind());
    assertEquals(503, sse.httpStatus());
    assertNull(sse.providerErrorCode());
    assertFalse(sse.metadata().retryable());

    ObjectNode numericOnly = MAPPER.createObjectNode();
    numericOnly.putObject("error").put("code", 503);
    assertNull(GeminiErrorMapper.mapSseErrorEnvelope(numericOnly).providerErrorCode());
  }

  @Test
  void propagatesExplicitRetryDirective() {
    ProviderException failure =
        GeminiErrorMapper.mapTransportException(
            httpStatus(
                503,
                "{\"error\":{\"status\":\"UNAVAILABLE\",\"code\":\"server_error\",\"retryable\":false}}"));
    assertFalse(failure.metadata().retryable());
    assertNull(failure.providerErrorCode());
    assertEquals(503, failure.httpStatus());
  }

  private static TransportException httpStatus(int status, String body) {
    return new TransportException(
        TransportErrorKind.HTTP_STATUS,
        "status",
        status,
        body == null ? null : body.getBytes(StandardCharsets.UTF_8),
        null,
        null);
  }

  /** HTTP 状态错误走生产入口：传输层失败经 mapTransportException 分类与格式化。 */
  private static ProviderException httpError(int status, String body) {
    return GeminiErrorMapper.mapTransportException(httpStatus(status, body));
  }

  /** 验证 HTTP 错误使用分类固定文案而非透传正文。 */
  @Test
  void maps400BadRequest() {
    String errorJson =
        """
        {
          "error": {
            "code": 400,
            "message": "Invalid field value",
            "status": "INVALID_ARGUMENT"
          }
        }
        """;
    ProviderException ex = httpError(400, errorJson);
    assertEquals(ProviderErrorKind.INVALID_REQUEST, ex.kind());
    assertEquals("HTTP 400: " + GeminiErrorMapper.MSG_INVALID_REQUEST, ex.getMessage());
    assertEquals(400, ex.httpStatus());
  }

  /** 验证 HTTP 401 及 403 映射为认证失败且固定文案保留状态前缀。 */
  @Test
  void maps401And403AuthErrors() {
    String unauth =
        "{\"error\":{\"code\":401,\"message\":\"API key not valid\",\"status\":\"UNAUTHENTICATED\"}}";
    ProviderException ex1 = httpError(401, unauth);
    assertEquals(ProviderErrorKind.AUTHENTICATION, ex1.kind());
    assertEquals("HTTP 401: " + GeminiErrorMapper.MSG_AUTH, ex1.getMessage());
    assertEquals(401, ex1.httpStatus());

    String denied =
        "{\"error\":{\"code\":403,\"message\":\"Quota exceeded\",\"status\":\"PERMISSION_DENIED\"}}";
    ProviderException ex2 = httpError(403, denied);
    assertEquals(ProviderErrorKind.AUTHENTICATION, ex2.kind());
    assertEquals("HTTP 403: " + GeminiErrorMapper.MSG_AUTH, ex2.getMessage());
    assertEquals(403, ex2.httpStatus());
  }

  /** 验证 HTTP 402 映射为 BILLING 固定文案。 */
  @Test
  void maps402BillingError() {
    ProviderException ex = httpError(402, "{}");
    assertEquals(ProviderErrorKind.BILLING, ex.kind());
    assertEquals("HTTP 402: " + GeminiErrorMapper.MSG_BILLING, ex.getMessage());
    assertEquals(402, ex.httpStatus());
  }

  /** 验证 HTTP 404 映射为 INVALID_REQUEST 固定文案。 */
  @Test
  void maps404NotFound() {
    String notFound =
        "{\"error\":{\"code\":404,\"message\":\"models/gemini-unknown not found\",\"status\":\"NOT_FOUND\"}}";
    ProviderException ex = httpError(404, notFound);
    assertEquals(ProviderErrorKind.INVALID_REQUEST, ex.kind());
    assertEquals("HTTP 404: " + GeminiErrorMapper.MSG_INVALID_REQUEST, ex.getMessage());
    assertEquals(404, ex.httpStatus());
  }

  /** 验证 HTTP 429 映射为 TRANSIENT 固定文案。 */
  @Test
  void maps429ResourceExhausted() {
    String rateLimit =
        "{\"error\":{\"code\":429,\"message\":\"Resource has been exhausted\",\"status\":\"RESOURCE_EXHAUSTED\"}}";
    ProviderException ex = httpError(429, rateLimit);
    assertEquals(ProviderErrorKind.TRANSIENT, ex.kind());
    assertEquals("HTTP 429: " + GeminiErrorMapper.MSG_TRANSIENT, ex.getMessage());
    assertEquals(429, ex.httpStatus());
  }

  /** 验证 HTTP 500/503 映射为 TRANSIENT 固定文案。 */
  @Test
  void maps500And503ServerErrors() {
    String internalJson = "{\"error\":{\"status\":\"INTERNAL\"}}";
    ProviderException ex1 = httpError(500, internalJson);
    assertEquals(ProviderErrorKind.TRANSIENT, ex1.kind());
    assertEquals("HTTP 500: " + GeminiErrorMapper.MSG_TRANSIENT, ex1.getMessage());
    assertEquals(500, ex1.httpStatus());

    String unavailJson = "{\"error\":{\"status\":\"UNAVAILABLE\"}}";
    ProviderException ex2 = httpError(503, unavailJson);
    assertEquals(ProviderErrorKind.TRANSIENT, ex2.kind());
    assertEquals("HTTP 503: " + GeminiErrorMapper.MSG_TRANSIENT, ex2.getMessage());
    assertEquals(503, ex2.httpStatus());
  }

  /** 验证 599/600 边界：只有标准 5xx 可重试，范围外状态不得变成 TRANSIENT。 */
  @Test
  void preservesNonStandardStatusClassification() {
    ProviderException http599 = httpError(599, null);
    assertEquals(ProviderErrorKind.TRANSIENT, http599.kind());
    assertEquals("HTTP 599: " + GeminiErrorMapper.MSG_TRANSIENT, http599.getMessage());
    assertEquals(599, http599.httpStatus());

    ProviderException http600 = httpError(600, null);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, http600.kind());
    assertEquals(GeminiErrorMapper.MSG_INVALID_RESPONSE, http600.getMessage());
    assertNull(http600.httpStatus());

    ObjectNode env599 = MAPPER.createObjectNode();
    env599.putObject("error").put("code", 599);
    ProviderException sse599 = GeminiErrorMapper.mapSseErrorEnvelope(env599);
    assertEquals(ProviderErrorKind.TRANSIENT, sse599.kind());
    assertEquals("HTTP 599: " + GeminiErrorMapper.MSG_TRANSIENT, sse599.getMessage());
    assertEquals(599, sse599.httpStatus());

    ObjectNode env600 = MAPPER.createObjectNode();
    env600.putObject("error").put("code", 600);
    ProviderException sse600 = GeminiErrorMapper.mapSseErrorEnvelope(env600);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, sse600.kind());
    assertEquals(GeminiErrorMapper.MSG_INVALID_RESPONSE, sse600.getMessage());
    assertNull(sse600.httpStatus());
  }

  /** 验证 TransportException 各个 kind 的精确映射与静默取消。 */
  @Test
  void mapsTransportExceptionKinds() {
    ProviderException nullEx = GeminiErrorMapper.mapTransportException(null);
    assertNotNull(nullEx);
    assertEquals(ProviderErrorKind.TRANSIENT, nullEx.kind());
    assertEquals(GeminiErrorMapper.MSG_TRANSIENT, nullEx.getMessage());

    assertNull(
        GeminiErrorMapper.mapTransportException(
            new TransportException(TransportErrorKind.CANCELLED, "cancelled")));

    ProviderException timeoutEx =
        GeminiErrorMapper.mapTransportException(
            new TransportException(TransportErrorKind.TIMEOUT, "timeout"));
    assertEquals(ProviderErrorKind.TRANSIENT, timeoutEx.kind());
    assertEquals("Gemini request timed out", timeoutEx.getMessage());

    ProviderException ioEx =
        GeminiErrorMapper.mapTransportException(
            new TransportException(TransportErrorKind.IO, "io"));
    assertEquals(ProviderErrorKind.TRANSIENT, ioEx.kind());
    assertEquals("Gemini I/O error", ioEx.getMessage());

    ProviderException invalidRespEx =
        GeminiErrorMapper.mapTransportException(
            new TransportException(TransportErrorKind.INVALID_RESPONSE, "invalid"));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, invalidRespEx.kind());
    assertEquals(GeminiErrorMapper.MSG_INVALID_RESPONSE, invalidRespEx.getMessage());

    TransportException httpEx =
        new TransportException(
            TransportErrorKind.HTTP_STATUS,
            "server error",
            500,
            "{\"error\":{\"status\":\"INTERNAL\"}}".getBytes(StandardCharsets.UTF_8),
            Map.of(),
            null);
    ProviderException peHttp = GeminiErrorMapper.mapTransportException(httpEx);
    assertEquals(ProviderErrorKind.TRANSIENT, peHttp.kind());
    assertEquals("HTTP 500: " + GeminiErrorMapper.MSG_TRANSIENT, peHttp.getMessage());
    assertEquals(500, peHttp.httpStatus());
  }

  /** 验证 SSE Error Envelope 的映射解析与边界情况。 */
  @Test
  void mapsSseErrorEnvelope() {
    ProviderException peNull = GeminiErrorMapper.mapSseErrorEnvelope(null);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, peNull.kind());
    assertEquals(GeminiErrorMapper.MSG_INVALID_RESPONSE, peNull.getMessage());

    assertNull(peNull.httpStatus());
    assertEquals(ModelFailureMetadata.TransportStage.STREAM, peNull.metadata().transportStage());

    ProviderException peArray =
        GeminiErrorMapper.mapSseErrorEnvelope(
            MAPPER.createArrayNode().add("fake-gemini-sse-credential"));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, peArray.kind());
    assertEquals(GeminiErrorMapper.MSG_INVALID_RESPONSE, peArray.getMessage());
    assertFalse(peArray.getMessage().contains("fake-gemini-sse-credential"));
    assertNull(peArray.httpStatus());
    assertEquals(ModelFailureMetadata.TransportStage.STREAM, peArray.metadata().transportStage());

    ObjectNode env1 = MAPPER.createObjectNode();
    ObjectNode err1 = env1.putObject("error");
    err1.put("status", "RESOURCE_EXHAUSTED");
    err1.put("code", 429);
    err1.put("details", "quota exhausted");
    ProviderException peEnv1 = GeminiErrorMapper.mapSseErrorEnvelope(env1);
    assertEquals(ProviderErrorKind.TRANSIENT, peEnv1.kind());
    assertEquals("HTTP 429: " + GeminiErrorMapper.MSG_TRANSIENT, peEnv1.getMessage());
    assertEquals(429, peEnv1.httpStatus());
    assertNull(peEnv1.providerErrorCode());
    assertEquals(ModelFailureMetadata.TransportStage.STREAM, peEnv1.metadata().transportStage());

    ObjectNode env2 = MAPPER.createObjectNode();
    env2.put("empty", true);
    ProviderException peEnv2 = GeminiErrorMapper.mapSseErrorEnvelope(env2);
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, peEnv2.kind());
    assertEquals(GeminiErrorMapper.MSG_INVALID_RESPONSE, peEnv2.getMessage());
  }

  /** 验证 HTTP 与 SSE 错误不回显合成凭据、上游 code、request ID 或 cf-ray。 */
  @Test
  void hidesUpstreamErrorDetailsAndGuardsTransportInternals() {
    String rawPayload =
        """
        {
          "error": {
            "code": "private_provider_code",
            "requestId": "private-request-id",
            "cfRay": "private-cf-ray",
            "message": "Key fake-gemini-key-123 is rejected at https://generativelanguage.googleapis.com?key=fake-gemini-key-123"
          }
        }
        """;
    ProviderException ex = httpError(400, rawPayload);
    assertNotNull(ex.getMessage());
    assertEquals("HTTP 400: " + GeminiErrorMapper.MSG_INVALID_REQUEST, ex.getMessage());
    assertEquals(400, ex.httpStatus());
    assertNull(ex.providerErrorCode());
    assertNull(ex.metadata().requestId());
    assertNull(ex.metadata().cfRay());
    assertFalse(ex.getMessage().contains("fake-gemini-key-123"));
    assertFalse(ex.getMessage().contains("private_provider_code"));
    assertFalse(ex.getMessage().contains("private-request-id"));
    assertFalse(ex.getMessage().contains("private-cf-ray"));

    ObjectNode sseError = MAPPER.createObjectNode();
    ObjectNode sseDetail = sseError.putObject("error");
    sseDetail.put("code", "private_provider_code");
    sseDetail.put("status", "UNAVAILABLE");
    sseDetail.put("requestId", "private-request-id");
    sseDetail.put("cfRay", "private-cf-ray");
    sseDetail.put("message", "fake-gemini-key-123 was rejected");
    ProviderException sse = GeminiErrorMapper.mapSseErrorEnvelope(sseError);
    assertEquals(ProviderErrorKind.TRANSIENT, sse.kind());
    assertEquals(GeminiErrorMapper.MSG_TRANSIENT, sse.getMessage());
    assertNull(sse.httpStatus());
    assertNull(sse.providerErrorCode());
    assertNull(sse.metadata().requestId());
    assertNull(sse.metadata().cfRay());
    assertFalse(sse.getMessage().contains("fake-gemini-key-123"));
    assertFalse(sse.getMessage().contains("private_provider_code"));
    assertFalse(sse.getMessage().contains("private-request-id"));
    assertFalse(sse.getMessage().contains("private-cf-ray"));

    TransportException tex =
        new TransportException(
            TransportErrorKind.HTTP_STATUS,
            "internal transport failure with key fake-gemini-key-123",
            400,
            rawPayload.getBytes(StandardCharsets.UTF_8),
            null,
            new RuntimeException("secret underlying transport cause"));
    ProviderException mapped = GeminiErrorMapper.mapTransportException(tex);
    assertEquals("HTTP 400: " + GeminiErrorMapper.MSG_INVALID_REQUEST, mapped.getMessage());
    assertFalse(mapped.getMessage().contains("internal transport failure"));
    assertNull(mapped.getCause());
  }

  @Test
  @DisplayName("正文缺失、空白、非 JSON 或被截断时仍使用固定文案")
  void testBodyVariantsAndTruncation() {
    // 无正文时带状态码回退
    ProviderException exNoBody401 = httpError(401, null);
    assertEquals(ProviderErrorKind.AUTHENTICATION, exNoBody401.kind());
    assertEquals("HTTP 401: " + GeminiErrorMapper.MSG_AUTH, exNoBody401.getMessage());

    ProviderException exNoBody402 = httpError(402, "");
    assertEquals(ProviderErrorKind.BILLING, exNoBody402.kind());
    assertEquals("HTTP 402: " + GeminiErrorMapper.MSG_BILLING, exNoBody402.getMessage());

    ProviderException exNoBody400 = httpError(400, null);
    assertEquals(ProviderErrorKind.INVALID_REQUEST, exNoBody400.kind());
    assertEquals("HTTP 400: " + GeminiErrorMapper.MSG_INVALID_REQUEST, exNoBody400.getMessage());

    ProviderException exNoBody500 = httpError(500, null);
    assertEquals(ProviderErrorKind.TRANSIENT, exNoBody500.kind());
    assertEquals("HTTP 500: " + GeminiErrorMapper.MSG_TRANSIENT, exNoBody500.getMessage());

    // 正文内容不影响固定错误文案
    String whitespace = "   \n\t  ";
    ProviderException exWhitespace = httpError(400, whitespace);
    assertEquals("HTTP 400: " + GeminiErrorMapper.MSG_INVALID_REQUEST, exWhitespace.getMessage());

    // 非 JSON 正文
    String html = "<html><body>Bad Gateway</body></html>";
    ProviderException exHtml = httpError(502, html);
    assertEquals(ProviderErrorKind.TRANSIENT, exHtml.kind());
    assertEquals("HTTP 502: " + GeminiErrorMapper.MSG_TRANSIENT, exHtml.getMessage());

    // 多行 Unicode 正文
    String unicodeBody = "Gemini 异常：\n状态：RESOURCE_EXHAUSTED \uD83D\uDCA5\n建议稍后重试";
    ProviderException exUnicode =
        GeminiErrorMapper.mapTransportException(
            new TransportException(
                TransportErrorKind.HTTP_STATUS,
                "err",
                429,
                unicodeBody.getBytes(StandardCharsets.UTF_8),
                null,
                null));
    assertEquals(ProviderErrorKind.TRANSIENT, exUnicode.kind());
    assertEquals("HTTP 429: " + GeminiErrorMapper.MSG_TRANSIENT, exUnicode.getMessage());

    // 截断正文标记
    byte[] truncatedBytes = "partial gemini error...".getBytes(StandardCharsets.UTF_8);
    TransportException exTruncated =
        new TransportException(
            TransportErrorKind.HTTP_STATUS, "err", 400, truncatedBytes, null, null);
    ProviderException peTruncated = GeminiErrorMapper.mapTransportException(exTruncated);
    assertEquals("HTTP 400: " + GeminiErrorMapper.MSG_INVALID_REQUEST, peTruncated.getMessage());
  }
}
