package fun.fengwk.kkstudio.web.environment.cluster;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalRequests;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryPage;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryQuery;
import fun.fengwk.kkstudio.platform.harness.task.HostAgentContext;

import java.io.IOException;
import java.util.UUID;

/**
 * Authenticates and executes host preparation only on this node's matching READY owner instance.
 * Handlers run without a transaction scope so no pooled connection stays checked out while the
 * Daemon answers.
 */
@RestController
@RequestMapping(
    EnvironmentInternalPaths.PREFIX + "/{environmentId}/host-preparation/{daemonInstanceId}")
public class EnvironmentHostPreparationInternalController {

  private static final int MAX_REQUEST_BYTES =
      EnvironmentHostPreparationOwnerClient.MAX_REQUEST_BYTES;
  private static final ObjectMapper MAPPER =
      JsonMapper.builder()
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .build();

  private final ClusterInternalAuthentication authentication;
  private final EnvironmentHostRoutes routes;
  private final EnvironmentHostPreparationAdapter adapter;

  public EnvironmentHostPreparationInternalController(
      ClusterInternalAuthentication authentication,
      EnvironmentHostRoutes routes,
      EnvironmentHostPreparationAdapter adapter) {
    this.authentication = authentication;
    this.routes = routes;
    this.adapter = adapter;
  }

  @PostMapping("/cwd")
  public Boolean directory(
      @PathVariable String environmentId,
      @PathVariable String daemonInstanceId,
      HttpServletRequest request) {
    authenticate(request);
    UUID environment = canonicalUuid(environmentId);
    UUID daemon = canonicalUuid(daemonInstanceId);
    var input = read(request, EnvironmentHostPreparationOwnerClient.DirectoryRequest.class);
    validateDirectoryRequest(input);
    HostStamp stamp = requireLocal(environment, daemon);
    boolean result = adapter.directory(stamp, input.cwd(), input.use());
    routes.requireLocal(stamp);
    return result;
  }

  @PostMapping("/directories")
  public HostDirectoryPage directories(
      @PathVariable String environmentId,
      @PathVariable String daemonInstanceId,
      HttpServletRequest request) {
    authenticate(request);
    HostDirectoryQuery input = read(request, HostDirectoryQuery.class);
    HostStamp stamp = requireLocal(canonicalUuid(environmentId), canonicalUuid(daemonInstanceId));
    HostDirectoryPage result = adapter.directories(stamp, input);
    routes.requireLocal(stamp);
    return result;
  }

  @PostMapping("/agent-context")
  public HostAgentContext agentContext(
      @PathVariable String environmentId,
      @PathVariable String daemonInstanceId,
      HttpServletRequest request) {
    authenticate(request);
    UUID environment = canonicalUuid(environmentId);
    UUID daemon = canonicalUuid(daemonInstanceId);
    var input = read(request, EnvironmentHostPreparationOwnerClient.ContextRequest.class);
    validateContextRequest(input);
    HostStamp stamp = requireLocal(environment, daemon);
    HostAgentContext result =
        adapter.agentContext(stamp, input.cwd(), input.skillNames(), input.builtinAgentsMdPath());
    routes.requireLocal(stamp);
    return result;
  }

  @PostMapping("/local-runtime")
  public EnvironmentHostPreparationOwnerClient.RuntimeResponse runtime(
      @PathVariable String environmentId,
      @PathVariable String daemonInstanceId,
      HttpServletRequest request) {
    authenticate(request);
    UUID environment = canonicalUuid(environmentId);
    UUID daemon = canonicalUuid(daemonInstanceId);
    var input = read(request, EnvironmentHostPreparationOwnerClient.RuntimeRequest.class);
    if (input.runtime() == null || input.runtime().isBlank() || input.runtime().length() > 128) {
      throw DomainException.validation("runtime", "Runtime name must be non-empty and bounded");
    }
    HostStamp stamp = requireLocal(environment, daemon);
    var result = adapter.runtime(stamp, input.runtime());
    routes.requireLocal(stamp);
    if (result instanceof EnvironmentHostQueries.RuntimeProbe.Available available) {
      return new EnvironmentHostPreparationOwnerClient.RuntimeResponse(
          true,
          available.version(),
          available.answer(),
          available.compact(),
          available.nativeAgent(),
          available.steer());
    }
    return new EnvironmentHostPreparationOwnerClient.RuntimeResponse(
        false, "", false, false, false, "");
  }

  private void authenticate(HttpServletRequest request) {
    authentication.verify(
        request.getMethod(),
        ClusterInternalRequests.canonicalPath(request),
        ClusterInternalRequests.authHeaders(request));
  }

  private static UUID canonicalUuid(String value) {
    try {
      UUID uuid = UUID.fromString(value);
      if (!uuid.toString().equals(value)) {
        throw DomainException.validation("request", "Internal path UUID must be canonical");
      }
      return uuid;
    } catch (IllegalArgumentException malformed) {
      throw DomainException.validation("request", "Internal path UUID must be canonical");
    }
  }

  private HostStamp requireLocal(UUID environmentId, UUID daemonInstanceId) {
    var stamp = new HostStamp(EnvironmentId.of(environmentId), daemonInstanceId);
    routes.requireLocal(stamp);
    return stamp;
  }

  private static void validateDirectoryRequest(
      EnvironmentHostPreparationOwnerClient.DirectoryRequest input) {
    if (input.cwd() == null
        || input.cwd().isBlank()
        || input.cwd().length() > 8192
        || input.use() == null) {
      throw DomainException.validation("request", "Directory query is incomplete or out of bounds");
    }
  }

  private static void validateContextRequest(
      EnvironmentHostPreparationOwnerClient.ContextRequest input) {
    if (input.cwd() == null
        || input.cwd().isBlank()
        || input.cwd().length() > 8192
        || input.skillNames() == null
        || input.skillNames().size() > 256
        || input.skillNames().stream()
            .anyMatch(name -> name == null || name.isBlank() || name.length() > 256)
        || (input.builtinAgentsMdPath() != null && input.builtinAgentsMdPath().length() > 8192)) {
      throw DomainException.validation(
          "request", "Agent context query is incomplete or out of bounds");
    }
  }

  private <T> T read(HttpServletRequest request, Class<T> type) {
    try {
      byte[] body = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
      if (body.length > MAX_REQUEST_BYTES) {
        throw new ResponseStatusException(
            HttpStatus.PAYLOAD_TOO_LARGE, "Internal request exceeds the allowed size");
      }
      T input = MAPPER.readValue(body, type);
      if (input == null) {
        throw DomainException.validation("request", "Internal request body is required");
      }
      return input;
    } catch (IOException | JacksonException failure) {
      throw DomainException.validation("request", "Malformed internal request");
    }
  }
}
