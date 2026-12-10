package fun.fengwk.kkstudio.web.environment.cluster;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterHttpTransport;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalErrors;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalErrors.Problem;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.DirectoryUse;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.RuntimeProbe;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryPage;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryQuery;
import fun.fengwk.kkstudio.platform.harness.task.HostAgentContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/** Authenticated, bounded, single-hop client for remote READY host preparation. */
@Component
public final class EnvironmentHostPreparationOwnerClient {

  static final int MAX_REQUEST_BYTES = 2 * 1024 * 1024;
  static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
  private static final ObjectMapper MAPPER =
      JsonMapper.builder()
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
          .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .build();

  private final ClusterHttpTransport transport;

  public EnvironmentHostPreparationOwnerClient(
      @Qualifier("clusterInternalHttpClient") HttpClient httpClient,
      ClusterInternalAuthentication authentication) {
    transport = new ClusterHttpTransport(httpClient, authentication);
  }

  boolean directory(
      ClusterOwnerRoute route,
      EnvironmentId environment,
      UUID daemon,
      String cwd,
      DirectoryUse use) {
    return post(
        route,
        environment,
        daemon,
        "cwd",
        new DirectoryRequest(cwd, use),
        Boolean.class,
        Duration.ofSeconds(use == DirectoryUse.FORK ? 12 : 17));
  }

  HostDirectoryPage directories(
      ClusterOwnerRoute route, EnvironmentId environment, UUID daemon, HostDirectoryQuery input) {
    return post(
        route,
        environment,
        daemon,
        "directories",
        input,
        HostDirectoryPage.class,
        Duration.ofSeconds(17));
  }

  HostAgentContext agentContext(
      ClusterOwnerRoute route,
      EnvironmentId environment,
      UUID daemon,
      String cwd,
      List<String> skills,
      String builtinPath) {
    return post(
        route,
        environment,
        daemon,
        "agent-context",
        new ContextRequest(cwd, skills, builtinPath),
        HostAgentContext.class,
        Duration.ofSeconds(17));
  }

  RuntimeProbe runtime(
      ClusterOwnerRoute route, EnvironmentId environment, UUID daemon, String runtime) {
    RuntimeResponse result =
        post(
            route,
            environment,
            daemon,
            "local-runtime",
            new RuntimeRequest(runtime),
            RuntimeResponse.class,
            Duration.ofSeconds(7));
    if (result.version() == null
        || result.steer() == null
        || (result.supported() && result.version().isBlank())) {
      throw EnvironmentHostQueries.unavailable(
          "Environment owner returned invalid Local runtime evidence");
    }
    return result.supported()
        ? new RuntimeProbe.Available(
            result.version(),
            result.answer(),
            result.compact(),
            result.nativeAgent(),
            result.steer())
        : new RuntimeProbe.Unsupported();
  }

  private <T> T post(
      ClusterOwnerRoute route,
      EnvironmentId environment,
      UUID daemon,
      String operation,
      Object request,
      Class<T> responseType,
      Duration timeout) {
    Objects.requireNonNull(route, "route");
    if (route.local()) {
      throw new IllegalArgumentException("local host route must be handled in process");
    }
    String path = EnvironmentHostPreparationPaths.path(environment.value(), daemon, operation);
    URI uri;
    try {
      uri = ClusterHttpTransport.resolveOrigin(route.internalUrl(), path);
      byte[] payload = MAPPER.writeValueAsBytes(request);
      if (payload.length > MAX_REQUEST_BYTES) {
        throw EnvironmentHostQueries.unavailable(
            "Host preparation request exceeds the internal limit");
      }
      ClusterHttpTransport.Response response =
          transport.exchange(
              uri, "POST", path, route.nodeInstanceId(), payload, MAX_RESPONSE_BYTES, timeout);
      if (response.statusCode() == 200) {
        T value = MAPPER.readValue(response.body(), responseType);
        if (value == null) {
          throw EnvironmentHostQueries.unavailable("Environment owner returned no host evidence");
        }
        return value;
      }
      throw mapFailure(response.statusCode(), response.body());
    } catch (TimeoutException
        | ExecutionException
        | IllegalArgumentException
        | JacksonException failure) {
      throw EnvironmentHostQueries.unavailable("Host preparation owner is unavailable", failure);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw EnvironmentHostQueries.unavailable(
          "Host preparation owner request interrupted", interrupted);
    } catch (ClusterHttpTransport.ResponseBodyTooLargeException failure) {
      throw EnvironmentHostQueries.unavailable(
          "Host preparation owner response exceeds the limit", failure);
    }
  }

  private static RuntimeException mapFailure(int status, byte[] body) {
    Problem problem = ClusterInternalErrors.parse(MAPPER, body);
    if (status == 409 && EnvironmentHostQueries.HOST_PREPARATION_STALE.equals(problem.reason())) {
      return EnvironmentHostQueries.stale("Host preparation route changed");
    }
    if (status == 409 && "HOST_CWD_PROBE_FAILED".equals(problem.reason())) {
      return DomainException.unavailable("HOST_CWD_PROBE_FAILED", "Host directory probe failed");
    }
    if (status == 409 && "AGENT_CONTEXT_UNAVAILABLE".equals(problem.reason())) {
      return DomainException.unavailable(
          "AGENT_CONTEXT_UNAVAILABLE",
          "Could not read Agent context from the selected Environment");
    }
    return EnvironmentHostQueries.unavailable("Host preparation owner returned status " + status);
  }

  public record DirectoryRequest(String cwd, DirectoryUse use) {}

  public record ContextRequest(String cwd, List<String> skillNames, String builtinAgentsMdPath) {}

  public record RuntimeRequest(String runtime) {}

  public record RuntimeResponse(
      boolean supported,
      String version,
      boolean answer,
      boolean compact,
      boolean nativeAgent,
      String steer) {}
}
