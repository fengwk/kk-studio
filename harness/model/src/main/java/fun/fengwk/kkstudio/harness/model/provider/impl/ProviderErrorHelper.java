package fun.fengwk.kkstudio.harness.model.provider.impl;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.ModelFailureMetadata;
import fun.fengwk.kkstudio.harness.model.provider.OutboundProxyConflictException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.TransportErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.TransportException;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.ToIntFunction;

/** HTTP 与 SSE 失败的共享边界：上游正文仅用于分类与重试判定，错误消息只使用本地文案和合法 HTTP 状态。 */
public final class ProviderErrorHelper {

  private ProviderErrorHelper() {}

  /**
   * 判断是否属于无需向上抛出异常的静默传输错误类型。
   *
   * <p>只有调用方主动取消保持静默。执行器拒绝与回调失败都是必须交付的终态，不能在这里全局吞掉。
   */
  public static boolean isSilentTransportKind(TransportErrorKind kind) {
    return kind == TransportErrorKind.CANCELLED;
  }

  /**
   * 仅把 100–599 的 HTTP 状态暴露为结构化元数据；越界返回 null，绝不从消息文本推断状态。3xx 等非预期状态同样保留实际值，供上层明确失败而不是当成无 HTTP 的破损响应。
   *
   * @param statusCode 传输层观察到的 HTTP 状态码
   * @return 100–599 时返回该状态，否则返回 null
   */
  public static Integer httpErrorStatus(int statusCode) {
    return statusCode >= 100 && statusCode <= 599 ? statusCode : null;
  }

  /**
   * 基于 HTTP 状态码的通用回退分类。
   *
   * @param status HTTP 状态码
   * @return 分类后的错误类别
   */
  public static ProviderErrorKind classifyHttpStatus(int status) {
    if (status == 401 || status == 403) {
      return ProviderErrorKind.AUTHENTICATION;
    }
    if (status == 402) {
      return ProviderErrorKind.BILLING;
    }
    if (status == 413) {
      return ProviderErrorKind.REQUEST_BODY_LIMIT;
    }
    if (status == 408 || status == 429 || (status >= 500 && status <= 599)) {
      return ProviderErrorKind.TRANSIENT;
    }
    if (status >= 400 && status < 500) {
      return ProviderErrorKind.INVALID_REQUEST;
    }
    if (status >= 500) {
      return ProviderErrorKind.TRANSIENT;
    }
    return ProviderErrorKind.INVALID_RESPONSE;
  }

  /** 四种协议共同的分类优先级。协议负责识别其原生错误信号，并决定无效请求是在瞬态错误之前还是之后判断。 Gemini 对非标准 600+ 状态使用不同的回退分类。 */
  public static ProviderErrorKind classify(
      int status,
      boolean authentication,
      boolean billing,
      boolean contextLimit,
      boolean requestBodyLimit,
      boolean invalidBeforeTransient,
      boolean transientError,
      boolean invalidAfterTransient,
      boolean rejectOutOfRangeStatus) {
    if (authentication || status == 401 || status == 403) {
      return ProviderErrorKind.AUTHENTICATION;
    }
    if (billing || status == 402) {
      return ProviderErrorKind.BILLING;
    }
    if (contextLimit) {
      return ProviderErrorKind.CONTEXT_LIMIT;
    }
    if (requestBodyLimit || status == 413) {
      return ProviderErrorKind.REQUEST_BODY_LIMIT;
    }
    if (invalidBeforeTransient) {
      return ProviderErrorKind.INVALID_REQUEST;
    }
    if (transientError || status == 429 || (status >= 500 && status <= 599)) {
      return ProviderErrorKind.TRANSIENT;
    }
    if (invalidAfterTransient) {
      return ProviderErrorKind.INVALID_REQUEST;
    }
    if (rejectOutOfRangeStatus && status >= 600) {
      return ProviderErrorKind.INVALID_RESPONSE;
    }
    return classifyHttpStatus(status);
  }

  /** 各协议 ErrorMapper 的本地分类文案。 */
  public record FallbackMessages(
      String authMessage,
      String billingMessage,
      String contextLimitMessage,
      String requestBodyLimitMessage,
      String invalidRequestMessage,
      String transientMessage,
      String invalidResponseMessage) {

    public String fallbackForKind(ProviderErrorKind kind) {
      return switch (kind) {
        case AUTHENTICATION -> authMessage;
        case BILLING -> billingMessage;
        case CONTEXT_LIMIT -> contextLimitMessage;
        case REQUEST_BODY_LIMIT -> requestBodyLimitMessage;
        case MEDIA_LIMIT -> requestBodyLimitMessage;
        case INVALID_REQUEST -> invalidRequestMessage;
        case TRANSIENT -> transientMessage;
        case OUTBOUND_PROXY_CONFLICT -> OutboundProxyConflictException.DIAGNOSTIC;
        case INVALID_RESPONSE, CANCELLED, NO_AVAILABLE_MODEL -> invalidResponseMessage;
      };
    }
  }

  /**
   * 将传输层异常转换为 {@link ProviderException} 的通用分类骨架。
   *
   * @param exception 传输层异常
   * @param providerPrefix 厂商名称前缀（如 "Anthropic", "OpenAI"）
   * @param httpClassifier HTTP_STATUS 异常的厂商特有分类逻辑
   * @param fallbacks 回退文案载体
   * @return 映射后的 ProviderException；仅 CANCELLED 返回 null
   */
  public static ProviderException mapTransportException(
      TransportException exception,
      String providerPrefix,
      Function<TransportException, ProviderErrorKind> httpClassifier,
      FallbackMessages fallbacks) {
    if (exception == null) {
      return new ProviderException(ProviderErrorKind.TRANSIENT, fallbacks.transientMessage());
    }
    if (isSilentTransportKind(exception.kind())) {
      return null;
    }
    if (exception.kind() == TransportErrorKind.TIMEOUT) {
      return new ProviderException(
          ProviderErrorKind.TRANSIENT,
          providerPrefix + " request timed out",
          null,
          null,
          transportMetadata(exception));
    }
    if (exception.kind() == TransportErrorKind.OUTBOUND_PROXY_CONFLICT) {
      return classifiedFailure(
          ProviderErrorKind.OUTBOUND_PROXY_CONFLICT, null, fallbacks, transportMetadata(exception));
    }
    if (exception.kind() == TransportErrorKind.IO) {
      return new ProviderException(
          ProviderErrorKind.TRANSIENT,
          providerPrefix + " I/O error",
          null,
          null,
          transportMetadata(exception));
    }
    if (exception.kind() == TransportErrorKind.INVALID_RESPONSE) {
      return classifiedFailure(
          ProviderErrorKind.INVALID_RESPONSE, null, fallbacks, transportMetadata(exception));
    }
    if (exception.kind() == TransportErrorKind.HTTP_STATUS) {
      return classifiedFailure(
          httpClassifier.apply(exception),
          httpErrorStatus(exception.statusCode()),
          fallbacks,
          transportMetadata(exception));
    }
    return new ProviderException(ProviderErrorKind.TRANSIENT, fallbacks.transientMessage());
  }

  /**
   * 将不带 HTTP 状态的 SSE error envelope 进行分类映射。
   *
   * @param errorEventNode SSE error 事件 JSON 节点
   * @param classifier 厂商特有的节点分类逻辑
   * @param fallbacks 本地分类文案
   * @return 映射后的 ProviderException
   */
  public static ProviderException mapSseErrorEnvelope(
      JsonNode errorEventNode,
      Function<JsonNode, ProviderErrorKind> classifier,
      FallbackMessages fallbacks) {
    return mapSseErrorEnvelope(errorEventNode, classifier, node -> 0, fallbacks);
  }

  /**
   * 将 SSE error envelope 进行分类映射的通用骨架。
   *
   * @param errorEventNode SSE error 事件 JSON 节点
   * @param classifier 厂商特有的节点分类逻辑
   * @param statusCodeExtractor 从 envelope 提取 HTTP 状态码；无状态协议返回 0
   * @param fallbacks 本地分类文案
   * @return 映射后的 ProviderException
   */
  public static ProviderException mapSseErrorEnvelope(
      JsonNode errorEventNode,
      Function<JsonNode, ProviderErrorKind> classifier,
      ToIntFunction<JsonNode> statusCodeExtractor,
      FallbackMessages fallbacks) {
    boolean object = errorEventNode != null && errorEventNode.isObject();
    return classifiedFailure(
        object ? classifier.apply(errorEventNode) : ProviderErrorKind.INVALID_RESPONSE,
        object ? httpErrorStatus(statusCodeExtractor.applyAsInt(errorEventNode)) : null,
        fallbacks,
        failureMetadata(errorEventNode, null, ModelFailureMetadata.TransportStage.STREAM));
  }

  private static ProviderException classifiedFailure(
      ProviderErrorKind kind,
      Integer status,
      FallbackMessages fallbacks,
      ModelFailureMetadata metadata) {
    String message = fallbacks.fallbackForKind(kind);
    if (status != null) {
      message = "HTTP " + status + ": " + message;
    }
    return new ProviderException(kind, message, status, null, metadata);
  }

  private static ModelFailureMetadata transportMetadata(TransportException exception) {
    ModelFailureMetadata.TransportStage stage = exception.transportStage();
    if (stage == null) {
      stage =
          exception.kind() == TransportErrorKind.HTTP_STATUS
              ? ModelFailureMetadata.TransportStage.BEFORE_HEADERS
              : ModelFailureMetadata.TransportStage.STREAM;
    }
    byte[] body = exception.errorBodyBytes();
    JsonNode node = null;
    if (body != null && body.length > 0) {
      try {
        node = HarnessJson.LENIENT_DECIMAL.readTree(body);
      } catch (JacksonException ignored) {
        node = null;
      }
    }
    return failureMetadata(node, exception.safeHeaders(), stage);
  }

  private static ModelFailureMetadata failureMetadata(
      JsonNode root, Map<String, List<String>> headers, ModelFailureMetadata.TransportStage stage) {
    JsonNode error = root != null && root.isObject() ? root.get("error") : null;
    if ((error == null || !error.isObject()) && root != null && root.isObject()) {
      JsonNode response = root.get("response");
      error = response != null && response.isObject() ? response.get("error") : null;
    }
    JsonNode source = error != null && error.isObject() ? error : root;
    Boolean retryable = booleanField(source, "retryable");
    if (retryable == null) {
      retryable = booleanField(source, "retry");
    }
    if (Boolean.TRUE.equals(booleanField(source, "terminal"))) {
      retryable = false;
    }
    Long retryAfterMillis = parseRetryAfter(firstHeader(headers, "retry-after"));
    return new ModelFailureMetadata(null, null, retryable, retryAfterMillis, null, null, stage);
  }

  private static Boolean booleanField(JsonNode node, String field) {
    if (node == null || !node.isObject()) {
      return null;
    }
    JsonNode value = node.get(field);
    return value != null && value.isBoolean() ? value.asBoolean() : null;
  }

  private static String firstHeader(Map<String, List<String>> headers, String name) {
    if (headers == null) {
      return null;
    }
    for (var entry : headers.entrySet()) {
      if (entry.getKey().equalsIgnoreCase(name) && !entry.getValue().isEmpty()) {
        return entry.getValue().getFirst();
      }
    }
    return null;
  }

  private static Long parseRetryAfter(String value) {
    if (value == null) {
      return null;
    }
    String normalized = value.trim();
    try {
      long seconds = Long.parseLong(normalized);
      return seconds < 0 ? 0L : Math.min(seconds, 3600L) * 1000L;
    } catch (NumberFormatException ignored) {
      try {
        long millis =
            Duration.between(
                    Instant.now(),
                    ZonedDateTime.parse(normalized, DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant())
                .toMillis();
        return Math.max(0L, Math.min(millis, 3_600_000L));
      } catch (DateTimeParseException | ArithmeticException invalid) {
        return null;
      }
    }
  }
}
