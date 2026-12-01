package fun.fengwk.kkstudio.ide.cluster;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeChangeDirectoryDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeCloseViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeManagedWindowDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeReadViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewBindingDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewSnapshotDTO;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.cluster.ClusterHttpTransport;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalErrors;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalErrors.Problem;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * 跨节点 IDE 元数据命令的简洁 HTTP 客户端：只承载小 metadata JSON（view 命令与 ViewDTO 回执），绝不传输环境字节。
 *
 * <p>每次调用最多一次认证 HTTP 请求，失败即上抛，绝不自动重放。响应体按配置上限读取，并在适用时受请求超时约束；大字节数据面由 gateway 宿主的流式客户端处理，不经过本类。
 */
public class IdeClusterClient {

  public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);

  private static final int DEFAULT_MAX_RESPONSE_BYTES = 64 * 1024;

  private final ObjectMapper objectMapper;
  private final ClusterHttpTransport transport;
  private final Duration requestTimeout;
  private final int maxResponseBytes;

  public IdeClusterClient(
      HttpClient httpClient,
      ObjectMapper objectMapper,
      ClusterInternalAuthentication authentication) {
    this(
        httpClient,
        objectMapper,
        authentication,
        DEFAULT_REQUEST_TIMEOUT,
        DEFAULT_MAX_RESPONSE_BYTES);
  }

  public IdeClusterClient(
      HttpClient httpClient,
      ObjectMapper objectMapper,
      ClusterInternalAuthentication authentication,
      Duration requestTimeout,
      int maxResponseBytes) {
    this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    this.transport = new ClusterHttpTransport(httpClient, authentication);
    this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
    if (maxResponseBytes <= 0) {
      throw new IllegalArgumentException("maxResponseBytes must be positive");
    }
    this.maxResponseBytes = maxResponseBytes;
  }

  public EnvironmentIdeViewDTO openView(
      EnvironmentId environmentId,
      ClusterOwnerRoute owner,
      String viewId,
      EnvironmentIdeOpenViewDTO request,
      StudioPrincipal principal) {
    return exchange(
        "PUT",
        IdeInternalPaths.withPrincipal(
            IdeInternalPaths.openViewPath(environmentId, viewId), principal),
        owner,
        request,
        EnvironmentIdeViewDTO.class);
  }

  public EnvironmentIdeViewDTO changeDirectory(
      EnvironmentId environmentId,
      ClusterOwnerRoute owner,
      String viewId,
      EnvironmentIdeChangeDirectoryDTO request,
      StudioPrincipal principal) {
    return exchange(
        "PUT",
        IdeInternalPaths.withPrincipal(
            IdeInternalPaths.directoryPath(environmentId, viewId), principal),
        owner,
        request,
        EnvironmentIdeViewDTO.class);
  }

  public List<EnvironmentIdeManagedWindowDTO> listManagedWindows(
      EnvironmentId environmentId, ClusterOwnerRoute owner, StudioPrincipal principal) {
    EnvironmentIdeManagedWindowDTO[] windows =
        exchange(
            "GET",
            IdeInternalPaths.withPrincipal(IdeInternalPaths.viewsPath(environmentId), principal),
            owner,
            null,
            EnvironmentIdeManagedWindowDTO[].class,
            true,
            false);
    if (windows == null || Arrays.stream(windows).anyMatch(Objects::isNull)) {
      throw DomainException.unavailable(
          "IDE_UNAVAILABLE", "cluster IDE owner returned an invalid window list");
    }
    return List.of(windows);
  }

  public EnvironmentIdeViewSnapshotDTO readView(
      EnvironmentId environmentId,
      ClusterOwnerRoute owner,
      String viewId,
      EnvironmentIdeReadViewDTO request,
      StudioPrincipal principal) {
    return exchange(
        "GET",
        IdeInternalPaths.withPrincipal(
            IdeInternalPaths.viewPath(environmentId, viewId, request), principal),
        owner,
        null,
        EnvironmentIdeViewSnapshotDTO.class,
        true,
        false);
  }

  public void focusTerminal(
      EnvironmentId environmentId,
      ClusterOwnerRoute owner,
      String viewId,
      EnvironmentIdeViewBindingDTO request,
      StudioPrincipal principal) {
    exchange(
        "POST",
        IdeInternalPaths.withPrincipal(
            IdeInternalPaths.terminalPath(environmentId, viewId), principal),
        owner,
        request,
        null);
  }

  public void openAttachment(
      EnvironmentId environmentId,
      ClusterOwnerRoute owner,
      String viewId,
      String sessionId,
      String resourceId,
      EnvironmentIdeViewBindingDTO request,
      StudioPrincipal principal) {
    exchange(
        "POST",
        IdeInternalPaths.withPrincipal(
            IdeInternalPaths.attachmentPath(environmentId, viewId, sessionId, resourceId),
            principal),
        owner,
        request,
        null);
  }

  public void collapseMobile(
      EnvironmentId environmentId,
      ClusterOwnerRoute owner,
      String viewId,
      EnvironmentIdeViewBindingDTO request,
      StudioPrincipal principal) {
    exchange(
        "POST",
        IdeInternalPaths.withPrincipal(
            IdeInternalPaths.mobileLayoutPath(environmentId, viewId), principal),
        owner,
        request,
        null);
  }

  public void closeView(
      EnvironmentId environmentId,
      ClusterOwnerRoute owner,
      String viewId,
      EnvironmentIdeCloseViewDTO request,
      StudioPrincipal principal) {
    exchange(
        "POST",
        IdeInternalPaths.withPrincipal(
            IdeInternalPaths.closePath(environmentId, viewId), principal),
        owner,
        request,
        null,
        request.isDiscard());
  }

  private <T> T exchange(
      String method, String path, ClusterOwnerRoute owner, Object body, Class<T> type) {
    return exchange(method, path, owner, body, type, true, true);
  }

  private <T> T exchange(
      String method,
      String path,
      ClusterOwnerRoute owner,
      Object body,
      Class<T> type,
      boolean boundedTime) {
    return exchange(method, path, owner, body, type, boundedTime, true);
  }

  private <T> T exchange(
      String method,
      String path,
      ClusterOwnerRoute owner,
      Object body,
      Class<T> type,
      boolean boundedTime,
      boolean commandMayHaveExecuted) {
    // Paths come from IdeInternalPaths and may contain an encoded query; the owner URL is trusted
    // registry data.
    URI uri = owner.internalUrl().resolve(path);
    byte[] requestBody = body == null ? null : writeRequestJson(body);
    ClusterHttpTransport.Response response;
    try {
      response =
          transport.exchange(
              uri,
              method,
              path,
              owner.nodeInstanceId(),
              requestBody,
              maxResponseBytes,
              boundedTime ? requestTimeout : null);
    } catch (TimeoutException error) {
      throw transportFailure("cluster IDE owner response timed out", error, commandMayHaveExecuted);
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw transportFailure("cluster IDE request was interrupted", error, commandMayHaveExecuted);
    } catch (ExecutionException error) {
      throw mapFailure(error.getCause(), commandMayHaveExecuted);
    }
    int status = response.statusCode();
    byte[] payload = response.body();
    String responseBody = new String(payload, StandardCharsets.UTF_8);
    if (status == 200) {
      return type == null ? null : readJson(responseBody, type);
    }
    if (status == 204) {
      return null;
    }
    Problem problem = ClusterInternalErrors.parse(objectMapper, payload);
    String detail =
        problem.detail() == null ? "cluster IDE owner rejected the request" : problem.detail();
    throw problemFailure(problem, detail);
  }

  private static DomainException mapFailure(Throwable cause, boolean commandMayHaveExecuted) {
    if (cause instanceof ClusterHttpTransport.ResponseBodyTooLargeException) {
      return DomainException.unavailable(
          "IDE_UNAVAILABLE", "cluster IDE owner response exceeds the metadata limit");
    }
    if (cause instanceof DomainException error) {
      return error;
    }
    if (cause instanceof TimeoutException) {
      return transportFailure(
          "cluster IDE owner response timed out", cause, commandMayHaveExecuted);
    }
    return transportFailure("cluster IDE owner is unreachable", cause, commandMayHaveExecuted);
  }

  private static DomainException transportFailure(
      String message, Throwable cause, boolean commandMayHaveExecuted) {
    String reason = commandMayHaveExecuted ? "IDE_OUTCOME_UNKNOWN" : "IDE_UNAVAILABLE";
    return DomainException.unavailable(reason, message, cause);
  }

  private static DomainException problemFailure(Problem problem, String detail) {
    String code = problem.code();
    String reason = problem.reason();
    if ("validation".equals(code)) {
      return hasReason(reason)
          ? DomainException.validationReason(reason, detail)
          : DomainException.validation("environment", detail);
    }
    if ("conflict".equals(code)) {
      return DomainException.conflict(hasReason(reason) ? reason : "IDE_CONFLICT", detail);
    }
    if ("unavailable".equals(code)) {
      return DomainException.unavailable(hasReason(reason) ? reason : "IDE_UNAVAILABLE", detail);
    }
    if ("not_found".equals(code)) {
      return DomainException.notFound("environment", detail);
    }
    if ("upstream_failed".equals(code)) {
      return DomainException.upstream("environment", detail);
    }
    if ("unauthorized".equals(code)) {
      return DomainException.unavailable("IDE_UNAUTHORIZED", detail);
    }
    return DomainException.unavailable("IDE_UNAVAILABLE", detail);
  }

  /** 只校验 reason 的结构，不猜测其语义；完整原因仍由 owner 提供。 */
  private static boolean hasReason(String reason) {
    if (reason == null || reason.isBlank()) {
      return false;
    }
    for (int index = 0; index < reason.length(); index++) {
      char c = reason.charAt(index);
      if (!(c >= 'A' && c <= 'Z') && !(c >= '0' && c <= '9') && c != '_') {
        return false;
      }
    }
    return reason.charAt(0) >= 'A' && reason.charAt(0) <= 'Z';
  }

  private byte[] writeRequestJson(Object body) {
    byte[] payload;
    try {
      payload = objectMapper.writeValueAsBytes(body);
    } catch (JacksonException error) {
      throw new IllegalStateException("cannot encode cluster IDE metadata request", error);
    }
    if (payload.length > IdeInternalPaths.MAX_METADATA_BODY_BYTES) {
      throw DomainException.validation(
          "environment", "cluster IDE metadata request body is too large");
    }
    return payload;
  }

  private <T> T readJson(String body, Class<T> type) {
    try {
      return objectMapper.readValue(body, type);
    } catch (JacksonException error) {
      throw DomainException.unavailable(
          "IDE_UNAVAILABLE", "cluster IDE owner returned an invalid response", error);
    }
  }
}
