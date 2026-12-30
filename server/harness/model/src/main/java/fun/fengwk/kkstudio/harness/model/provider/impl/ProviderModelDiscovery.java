package fun.fengwk.kkstudio.harness.model.provider.impl;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.model.provider.OutboundProxyConflictException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderEndpoint;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpRequestSender;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;

/**
 * 通过 Provider 自身的模型列表接口发现可用模型 id，供 Catalog 添加模型时预填。
 *
 * <p>每种协议只读取一页：OpenAI 兼容接口 {@code GET <baseUrl>/models}；Anthropic {@code GET
 * <base>/v1/models?limit=1000}；Gemini {@code GET <baseUrl>/models?pageSize=1000}，只保留支持 {@code
 * generateContent} 的模型。结果去重排序；凭据只放在请求头里，错误消息不回显 baseUrl 或凭据。
 */
public final class ProviderModelDiscovery {

  static final int MAX_BODY_BYTES = 4 * 1024 * 1024;
  private static final String ANTHROPIC_VERSION = "2023-06-01";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final HttpRequestSender requestSender;
  private final Duration timeout;

  public ProviderModelDiscovery(HttpRequestSender requestSender, Duration timeout) {
    this.requestSender = Objects.requireNonNull(requestSender, "requestSender");
    this.timeout = Objects.requireNonNull(timeout, "timeout");
  }

  /**
   * 列出 Provider 当前公布的模型 id。
   *
   * @throws IllegalArgumentException baseUrl 缺失或不是合法的 http(s) 地址
   * @throws InvalidCredentialHeader 凭据不是合法的 HTTP 请求头值
   * @throws Failure 上游不可达、返回非 2xx 或返回无法识别的正文
   */
  public List<String> listModelIds(ProviderType type, String baseUrl, String credential) {
    Objects.requireNonNull(type, "type");
    HttpRequest.Builder request =
        HttpRequest.newBuilder(modelsUri(type, baseUrl))
            .GET()
            .timeout(timeout)
            .header("Accept", "application/json");
    boolean hasCredential = credential != null && !credential.isBlank();
    switch (type) {
      case OPENAI, OPENAI_RESPONSES -> {
        if (hasCredential) {
          credentialHeader(request, "Authorization", "Bearer " + credential);
        }
      }
      case ANTHROPIC -> {
        request.header("anthropic-version", ANTHROPIC_VERSION);
        if (hasCredential) {
          credentialHeader(request, "x-api-key", credential);
          credentialHeader(request, "Authorization", "Bearer " + credential);
        }
      }
      case GOOGLE -> {
        if (hasCredential) {
          credentialHeader(request, "x-goog-api-key", credential);
        }
      }
    }
    return parse(type, send(request.build()));
  }

  private static void credentialHeader(HttpRequest.Builder request, String name, String value) {
    try {
      request.header(name, value);
    } catch (IllegalArgumentException invalid) {
      throw new InvalidCredentialHeader();
    }
  }

  static URI modelsUri(ProviderType type, String baseUrl) {
    URI base = ProviderEndpoint.parse(baseUrl);
    String suffix =
        switch (type) {
          case OPENAI, OPENAI_RESPONSES -> "/models";
          case ANTHROPIC -> (base.getRawPath().endsWith("/v1") ? "" : "/v1") + "/models?limit=1000";
          case GOOGLE -> "/models?pageSize=1000";
        };
    return URI.create(base + suffix);
  }

  private byte[] send(HttpRequest request) {
    HttpRequestSender.Response response;
    try {
      response = requestSender.send(request, timeout);
    } catch (OutboundProxyConflictException conflict) {
      throw new Failure(OutboundProxyConflictException.DIAGNOSTIC);
    } catch (IOException unreachable) {
      throw new Failure("Provider model list request failed: " + unreachable.getClass().getName());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new Failure("Provider model list request was interrupted");
    }
    byte[] body;
    try (response;
        InputStream stream = response.body()) {
      int status = response.statusCode();
      if (status < 200 || status >= 300) {
        throw new Failure("Provider model list returned HTTP " + status);
      }
      body = stream.readNBytes(MAX_BODY_BYTES + 1);
    } catch (IOException readFailure) {
      throw new Failure("Provider model list response could not be read");
    }
    if (body.length > MAX_BODY_BYTES) {
      throw new Failure("Provider model list response exceeds " + MAX_BODY_BYTES + " bytes");
    }
    return body;
  }

  private static List<String> parse(ProviderType type, byte[] body) {
    JsonNode root;
    try {
      root = JSON.readTree(body);
    } catch (JacksonException invalid) {
      throw new Failure("Provider model list response is not JSON");
    }
    boolean google = type == ProviderType.GOOGLE;
    JsonNode items = root.path(google ? "models" : "data");
    if (!items.isArray()) {
      throw new Failure(
          "Provider model list response has no " + (google ? "models" : "data") + " array");
    }
    TreeSet<String> ids = new TreeSet<>();
    for (JsonNode item : items) {
      String id = google ? googleModelId(item) : item.path("id").asString(null);
      if (id != null && !id.isBlank()) {
        ids.add(id.strip());
      }
    }
    return List.copyOf(ids);
  }

  private static String googleModelId(JsonNode item) {
    boolean generates = false;
    for (JsonNode method : item.path("supportedGenerationMethods")) {
      generates |= "generateContent".equals(method.asString(null));
    }
    String name = item.path("name").asString(null);
    if (!generates || name == null) {
      return null;
    }
    return name.startsWith("models/") ? name.substring("models/".length()) : name;
  }

  /** 凭据请求头无效；不保留可能包含原值的底层异常。 */
  public static final class InvalidCredentialHeader extends IllegalArgumentException {

    private InvalidCredentialHeader() {
      super("invalid provider credential header value");
    }
  }

  /** 上游模型列表不可用；消息可直接展示给用户，不含 baseUrl 或凭据。 */
  public static final class Failure extends RuntimeException {

    public Failure(String message) {
      super(message);
    }
  }
}
