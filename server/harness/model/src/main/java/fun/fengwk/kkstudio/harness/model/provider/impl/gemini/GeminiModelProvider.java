package fun.fengwk.kkstudio.harness.model.provider.impl.gemini;

import fun.fengwk.kkstudio.harness.model.provider.ModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.PreparedProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderEndpoint;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamHandler;
import fun.fengwk.kkstudio.harness.model.provider.RequestLimitsPresets;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderSseCall;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderStreamBridge;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpSseTransport;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.Objects;
import java.util.Optional;

/** Google AI Gemini GenerateContent 流式模型提供商实现。 */
public final class GeminiModelProvider implements ModelProvider {

  private static final String API_KEY_HEADER = "x-goog-api-key";

  private final HttpSseTransport transport;
  private final ProviderDescriptor descriptor;
  private final String apiKey;
  private final GeminiRequestEncoder encoder;

  public GeminiModelProvider(
      HttpSseTransport transport, ProviderDescriptor descriptor, String apiKey) {
    this.transport = Objects.requireNonNull(transport, "transport");
    this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
    this.apiKey = apiKey;
    // 此处仅校验端点；请求 URL 由 resolveStreamUri 根据模型标识在请求时解析。
    ProviderEndpoint.parse(descriptor.endpoint());
    this.encoder = new GeminiRequestEncoder();
  }

  @Override
  public void stream(ProviderRequest request, ProviderStreamHandler handler) {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(handler, "handler");

    ProviderStreamBridge bridge = new ProviderStreamBridge(handler);

    Optional<PreparedProviderRequest> prepared = prepareBytes(request, bridge);
    if (prepared.isEmpty()) {
      return;
    }
    // 按端点已知限制检查最终 body；超限不发送，HTTP 请求直接使用该字节。
    byte[] body = prepared.get().body();

    URI streamUri;
    try {
      streamUri =
          GeminiEndpoints.resolveStreamUri(descriptor.endpoint(), request.model().modelId());
    } catch (IllegalArgumentException ex) {
      bridge.emitError(
          new ProviderException(
              ProviderErrorKind.INVALID_REQUEST, "invalid model name for Gemini endpoint"));
      return;
    }

    HttpRequest httpRequest = buildHttpRequest(streamUri, body, bridge);
    if (httpRequest == null) {
      return;
    }

    GeminiStreamAccumulator accumulator = new GeminiStreamAccumulator(request, descriptor, bridge);

    ProviderSseCall.run(
        transport,
        httpRequest,
        descriptor.modelCallTimeoutPolicy(),
        bridge,
        event -> accumulator.handleEvent(event.data()),
        accumulator::finish,
        GeminiErrorMapper::mapTransportException);
  }

  /** 编码请求并做端点限制校验；失败已通过 bridge 上报，返回空表示调用结束。 */
  private Optional<PreparedProviderRequest> prepareBytes(
      ProviderRequest request, ProviderStreamBridge bridge) {
    GeminiEncodedRequest encoded;
    try {
      encoded = encoder.encode(request, descriptor);
    } catch (ProviderException exception) {
      bridge.emitError(exception);
      return Optional.empty();
    }
    PreparedProviderRequest prepared =
        PreparedProviderRequest.prepare(
            request,
            encoded.bodyUtf8Bytes(),
            RequestLimitsPresets.resolve(descriptor.type(), descriptor.endpoint()));
    Optional<ProviderException> violation = prepared.limitViolation();
    if (violation.isPresent()) {
      bridge.emitError(violation.get());
      return Optional.empty();
    }
    return Optional.of(prepared);
  }

  /** 组装流式 POST；header 非法时已通过 bridge 上报，返回 null 表示调用结束。 */
  private HttpRequest buildHttpRequest(URI streamUri, byte[] body, ProviderStreamBridge bridge) {
    try {
      HttpRequest.Builder requestBuilder =
          HttpRequest.newBuilder(streamUri)
              .POST(HttpRequest.BodyPublishers.ofByteArray(body))
              .header("Content-Type", "application/json")
              .header("Accept", "text/event-stream");
      if (apiKey != null && !apiKey.isBlank()) {
        requestBuilder.header(API_KEY_HEADER, apiKey);
      }
      return requestBuilder.build();
    } catch (IllegalArgumentException ex) {
      bridge.emitError(
          new ProviderException(ProviderErrorKind.INVALID_REQUEST, "invalid request header value"));
      return null;
    }
  }
}
