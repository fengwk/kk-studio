package fun.fengwk.kkstudio.platform.harness.realtime;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.realtime.RealtimePayloadLimits;
import fun.fengwk.kkstudio.harness.api.realtime.RealtimePayloadUnavailableException;
import fun.fengwk.kkstudio.harness.spi.RealtimePayloadFetcher;
import fun.fengwk.kkstudio.platform.cluster.ClusterHttpTransport;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalErrors;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * 跨节点 realtime oversize payload 的最小 JDK HTTP 客户端。
 *
 * <p>目标 origin 只从 {@code cluster_node} 当前有效租约解析，绝不使用 NOTIFY 携带的 URL 或请求 Host。请求使用现有内部 HMAC 认证，GET
 * 路径只含 canonical UUID；响应体与总读取时间都有硬上限，超时/非 200/无效 origin 一律映射为 {@link
 * RealtimePayloadUnavailableException}，绝不重试。返回的 canonical JSON 由调用方再做 Thread 关联校验。
 */
public final class ClusterRealtimePayloadClient implements RealtimePayloadFetcher {

  /** 回拉必须短于实时 LISTEN 可接受的最坏阻塞；覆盖连接、响应头与 body 读取。 */
  public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(2);

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();

  private final ClusterHttpTransport transport;
  private final ClusterNodeRegistry nodeRegistry;
  private final Duration requestTimeout;
  private final int maxResponseBytes;

  public ClusterRealtimePayloadClient(
      HttpClient httpClient,
      ClusterInternalAuthentication authentication,
      ClusterNodeRegistry nodeRegistry) {
    this(
        httpClient,
        authentication,
        nodeRegistry,
        DEFAULT_REQUEST_TIMEOUT,
        RealtimePayloadLimits.MAX_EVENT_BYTES);
  }

  public ClusterRealtimePayloadClient(
      HttpClient httpClient,
      ClusterInternalAuthentication authentication,
      ClusterNodeRegistry nodeRegistry,
      Duration requestTimeout,
      int maxResponseBytes) {
    this.transport = new ClusterHttpTransport(httpClient, authentication);
    this.nodeRegistry = Objects.requireNonNull(nodeRegistry, "nodeRegistry");
    this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
    if (requestTimeout.isZero() || requestTimeout.isNegative()) {
      throw new IllegalArgumentException("requestTimeout must be positive");
    }
    if (maxResponseBytes <= 0) {
      throw new IllegalArgumentException("maxResponseBytes must be positive");
    }
    this.maxResponseBytes = maxResponseBytes;
  }

  /** 回拉一条 canonical event JSON；任何失败都是明确 unavailable，不返回截断内容。 */
  @Override
  public String fetch(UUID originNodeId, UUID threadId, UUID payloadId) {
    Objects.requireNonNull(originNodeId, "originNodeId");
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(payloadId, "payloadId");
    URI origin =
        nodeRegistry
            .liveInternalOrigin(originNodeId)
            .orElseThrow(
                () ->
                    new RealtimePayloadUnavailableException(
                        "realtime payload origin has no live cluster node lease"));
    String path = RealtimeInternalPaths.realtimePayloadPath(payloadId);
    URI uri = resolveStrictly(origin, path);
    try {
      ClusterHttpTransport.Response response =
          transport.exchange(
              uri, "GET", path, originNodeId, null, maxResponseBytes, requestTimeout);
      byte[] body = response.body();
      if (response.statusCode() != 200) {
        ClusterInternalErrors.Problem problem = ClusterInternalErrors.parse(MAPPER, body);
        if (response.statusCode() == 404 && "not_found".equals(problem.code())) {
          throw new RealtimePayloadUnavailableException("realtime payload was not found");
        }
        throw new RealtimePayloadUnavailableException(
            "realtime payload origin returned status " + response.statusCode());
      }
      return new String(body, StandardCharsets.UTF_8);
    } catch (TimeoutException error) {
      throw new RealtimePayloadUnavailableException("realtime payload request timed out", error);
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new RealtimePayloadUnavailableException(
          "realtime payload request was interrupted", error);
    } catch (ExecutionException error) {
      Throwable cause = error.getCause();
      if (cause instanceof ClusterHttpTransport.ResponseBodyTooLargeException) {
        throw new RealtimePayloadUnavailableException(
            "realtime payload response exceeds the event limit");
      }
      if (cause instanceof RealtimePayloadUnavailableException unavailable) {
        throw unavailable;
      }
      throw new RealtimePayloadUnavailableException(
          "realtime payload origin is unavailable", cause);
    }
  }

  /** origin 必须已经是裸 http(s) origin；解析后的 authority/path 也必须是固定内部路径。 */
  private static URI resolveStrictly(URI origin, String path) {
    try {
      return ClusterHttpTransport.resolveOrigin(origin, path);
    } catch (IllegalArgumentException error) {
      throw new RealtimePayloadUnavailableException(
          "realtime payload origin is not trusted", error);
    }
  }
}
