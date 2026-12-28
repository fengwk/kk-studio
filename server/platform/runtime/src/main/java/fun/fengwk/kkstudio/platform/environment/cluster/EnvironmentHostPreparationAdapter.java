package fun.fengwk.kkstudio.platform.environment.cluster;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.environment.LocalRuntimeIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityBusyException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCall;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTerminationCause;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClient;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalInventoryQuery;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalInventoryResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalModelList;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalModelQuery;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalRuntimeCapability;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalRuntimeProbe;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnResult;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonInstanceMismatchException;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentLocalRuntimeDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.DirectoryUse;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.RuntimeProbe;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryPage;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryQuery;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** Executes bounded preparation queries against this node's exact READY Daemon instance. */
final class EnvironmentHostPreparationAdapter {

  private static final JsonMapper HOST_CONTEXT_JSON =
      JsonValues.strictBuilder(JsonMapper.builder())
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .build();
  private static final Pattern DIRECTORY_RESULT =
      Pattern.compile(
          "path: [^\\r\\n]+\\nkind: directory\\n\\n\\[Showing 0 entries of [0-9]+\\.\\]");

  private final EnvironmentDaemonServer daemons;
  private final EnvironmentHostRoutes routes;
  private final SystemSettingsSnapshot settings;

  EnvironmentHostPreparationAdapter(
      EnvironmentDaemonServer daemons,
      EnvironmentHostRoutes routes,
      SystemSettingsSnapshot settings) {
    this.daemons = daemons;
    this.routes = routes;
    this.settings = settings;
  }

  boolean directory(HostStamp stamp, String cwd, DirectoryUse use) {
    var args = JsonNodeFactory.instance.objectNode().put("path", cwd);
    Duration timeout;
    String imageTier;
    if (use == DirectoryUse.SESSION_CREATE) {
      args.put("limit", 1);
      timeout = Duration.ofSeconds(15);
      imageTier = "720P";
    } else {
      var os = routes.operatingSystem(stamp);
      try {
        DaemonWorkdirSyntax.requireAbsolute(cwd, os);
      } catch (IllegalArgumentException invalid) {
        return false;
      }
      args.put("offset", Integer.MAX_VALUE).put("limit", 1);
      timeout = Duration.ofSeconds(10);
      imageTier = settings.get().storageMedia().imageTier().wireName();
    }
    EnvironmentCapabilityResult result =
        invoke(stamp, EnvironmentCapabilityIds.FS_READ, JsonValues.write(args), timeout, imageTier);
    if (result.error()) {
      JsonNode body = directoryDetails(result);
      String code = body.path("code").asString("");
      if ("INVALID_ARGUMENT".equals(code) || "NOT_FOUND".equals(code)) {
        return false;
      }
      throw DomainException.unavailable("HOST_CWD_PROBE_FAILED", "Host directory probe failed");
    }
    if (use == DirectoryUse.SESSION_CREATE) {
      JsonNode body = directoryDetails(result);
      return body.path("kind").isString() && "directory".equals(body.path("kind").stringValue());
    }
    return result.contents().size() == 1
        && result.contents().getFirst() instanceof TextResultContent content
        && DIRECTORY_RESULT.matcher(content.text()).matches();
  }

  private static JsonNode directoryDetails(EnvironmentCapabilityResult result) {
    try {
      JsonNode details = JsonValues.readTree(result.detailsJson());
      if (details != null && details.isObject()) {
        return details;
      }
    } catch (IllegalArgumentException malformed) {
      throw EnvironmentHostQueries.unavailable(
          "Host directory probe returned invalid details", malformed);
    }
    throw EnvironmentHostQueries.unavailable("Host directory probe returned invalid details");
  }

  HostDirectoryPage directories(HostStamp stamp, HostDirectoryQuery input) {
    var args = JsonNodeFactory.instance.objectNode();
    if (input.path() != null) {
      try {
        args.put(
            "path",
            DaemonWorkdirSyntax.requireAbsolute(input.path(), routes.operatingSystem(stamp)));
      } catch (IllegalArgumentException invalid) {
        throw DomainException.validation("path", "Invalid directory path for this Environment");
      }
    }
    if (input.after() != null) {
      args.put("after", input.after());
    }
    var result =
        invoke(
            stamp,
            EnvironmentCapabilityIds.HOST_DIRECTORIES,
            JsonValues.write(args),
            Duration.ofSeconds(15),
            null);
    if (result.error()) {
      throw EnvironmentHostQueries.unavailable(
          "Cannot browse this directory on the selected Environment");
    }
    try {
      return Objects.requireNonNull(
          HOST_CONTEXT_JSON.readValue(result.detailsJson(), HostDirectoryPage.class));
    } catch (RuntimeException malformed) {
      throw EnvironmentHostQueries.unavailable(
          "Invalid directory listing from the selected Environment", malformed);
    }
  }

  HostAgentContext agentContext(
      HostStamp stamp,
      String cwd,
      List<UUID> skillIds,
      List<String> builtinAgentsMdPaths,
      boolean skillsOnly,
      boolean useProjectSkills) {
    var args =
        JsonNodeFactory.instance
            .objectNode()
            .put("cwd", cwd)
            .put("skillsOnly", skillsOnly)
            .put("useProjectSkills", useProjectSkills);
    args.set("skillIds", HOST_CONTEXT_JSON.valueToTree(skillIds));
    args.set("builtinAgentsMdPaths", HOST_CONTEXT_JSON.valueToTree(builtinAgentsMdPaths));
    EnvironmentCapabilityResult result =
        invoke(
            stamp,
            EnvironmentCapabilityIds.AGENT_CONTEXT,
            JsonValues.write(args),
            Duration.ofSeconds(15),
            null);
    if (result.error()) {
      throw DomainException.unavailable(
          "AGENT_CONTEXT_UNAVAILABLE",
          "Could not read Agent context from the selected Environment");
    }
    try {
      var context = HOST_CONTEXT_JSON.readValue(result.detailsJson(), HostAgentContext.class);
      if (context == null || context.skills().size() < skillIds.size()) {
        throw new IllegalArgumentException("Incomplete host context");
      }
      return context;
    } catch (RuntimeException malformed) {
      throw DomainException.unavailable(
          "AGENT_CONTEXT_UNAVAILABLE",
          "Could not read Agent context from the selected Environment",
          malformed);
    }
  }

  RuntimeProbe runtime(HostStamp stamp, String runtime) {
    EnvironmentLocalTurnClient localTurn =
        daemons
            .localTurn(stamp.environmentId().value())
            .orElseThrow(
                () -> EnvironmentHostQueries.unavailable("Local runtime probe is unavailable"));
    var identity = localTurn.routeIdentity();
    if (!stamp.environmentId().value().equals(identity.environmentId())
        || !stamp.daemonInstanceId().toString().equals(identity.daemonInstanceId())) {
      throw EnvironmentHostQueries.stale("Daemon instance changed during host preparation");
    }
    LocalTurnControl request =
        LocalTurnControl.newBuilder()
            .setRunId(UUID.randomUUID().toString())
            .setRequestId(UUID.randomUUID().toString())
            .setProbe(LocalRuntimeProbe.newBuilder().addRuntimes(runtime))
            .build();
    try {
      var response = localTurn.exchange(request, Duration.ofSeconds(5)).get(5, TimeUnit.SECONDS);
      if (!response.getErrorCode().isEmpty()
          || !request.getRunId().equals(response.getRunId())
          || !request.getRequestId().equals(response.getRequestId())
          || response.getCapabilitiesCount() > 1) {
        throw EnvironmentHostQueries.unavailable("Local runtime probe failed");
      }
      if (response.getCapabilitiesCount() == 0) {
        throw EnvironmentHostQueries.unavailable(
            "Local runtime probe returned no capability result");
      }
      LocalRuntimeCapability capability = response.getCapabilities(0);
      if (!runtime.equals(capability.getRuntime())) {
        throw EnvironmentHostQueries.unavailable(
            "Local runtime probe returned a mismatched capability");
      }
      if (capability.getProbeFailed()) {
        throw EnvironmentHostQueries.unavailable("Local runtime probe failed");
      }
      if (!capability.getInstalled() || !capability.getSupported()) {
        return new RuntimeProbe.Unsupported();
      }
      if (capability.getVersion().isBlank()) {
        throw EnvironmentHostQueries.unavailable("Local runtime probe omitted its version");
      }
      return new RuntimeProbe.Available(
          capability.getVersion(),
          capability.getAnswer(),
          "approval".equals(capability.getPermissionMode()),
          capability.getCompact(),
          capability.getNativeAgent(),
          capability.getSteer());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw EnvironmentHostQueries.unavailable("Local runtime probe interrupted", interrupted);
    } catch (ExecutionException
        | TimeoutException
        | EnvironmentCapabilityBusyException
        | EnvironmentCapabilityUnavailableException failed) {
      throw EnvironmentHostQueries.unavailable("Local runtime probe failed", failed);
    }
  }

  List<EnvironmentLocalRuntimeDTO> localRuntimes(HostStamp stamp) {
    EnvironmentLocalTurnClient localTurn =
        daemons
            .localTurn(stamp.environmentId().value())
            .orElseThrow(
                () -> EnvironmentHostQueries.unavailable("Local runtime probe is unavailable"));
    var identity = localTurn.routeIdentity();
    if (!stamp.environmentId().value().equals(identity.environmentId())
        || !stamp.daemonInstanceId().toString().equals(identity.daemonInstanceId())) {
      throw EnvironmentHostQueries.stale("Daemon instance changed during host preparation");
    }
    List<String> runtimes = LocalRuntimeIds.ALL;
    try {
      LocalTurnControl request =
          LocalTurnControl.newBuilder()
              .setRunId(UUID.randomUUID().toString())
              .setRequestId(UUID.randomUUID().toString())
              .setProbe(LocalRuntimeProbe.newBuilder().addAllRuntimes(runtimes))
              .build();
      LocalTurnResult response =
          localTurn.exchange(request, Duration.ofSeconds(15)).get(15, TimeUnit.SECONDS);
      if (!response.getErrorCode().isEmpty()
          || !request.getRunId().equals(response.getRunId())
          || !request.getRequestId().equals(response.getRequestId())
          || response.getCapabilitiesCount() != runtimes.size()
          || response.hasModels()) {
        throw EnvironmentHostQueries.unavailable("Local runtime probe failed");
      }
      List<EnvironmentLocalRuntimeDTO> result = new ArrayList<>(runtimes.size());
      for (int index = 0; index < runtimes.size(); index++) {
        LocalRuntimeCapability capability = response.getCapabilities(index);
        if (!runtimes.get(index).equals(capability.getRuntime())) {
          throw EnvironmentHostQueries.unavailable(
              "Local runtime probe returned a mismatched capability");
        }
        result.add(
            new EnvironmentLocalRuntimeDTO(
                capability.getRuntime(),
                capability.getVersion(),
                capability.getInstalled(),
                capability.getSupported(),
                capability.getNativeAgent(),
                capability.hasPermissionMode() ? capability.getPermissionMode() : null,
                capability.getProbeFailed()));
      }
      return List.copyOf(result);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw EnvironmentHostQueries.unavailable("Local runtime probe interrupted", interrupted);
    } catch (ExecutionException
        | TimeoutException
        | EnvironmentCapabilityBusyException
        | EnvironmentCapabilityUnavailableException failed) {
      throw EnvironmentHostQueries.unavailable("Local runtime probe failed", failed);
    }
  }

  LocalModelList localModels(HostStamp stamp, String runtime, String cwd) {
    EnvironmentLocalTurnClient localTurn =
        daemons
            .localTurn(stamp.environmentId().value())
            .orElseThrow(
                () -> EnvironmentHostQueries.unavailable("Local model listing is unavailable"));
    var identity = localTurn.routeIdentity();
    if (!stamp.environmentId().value().equals(identity.environmentId())
        || !stamp.daemonInstanceId().toString().equals(identity.daemonInstanceId())) {
      throw EnvironmentHostQueries.stale("Daemon instance changed during host preparation");
    }
    LocalTurnControl request =
        LocalTurnControl.newBuilder()
            .setRequestId(UUID.randomUUID().toString())
            .setListModels(LocalModelQuery.newBuilder().setRuntime(runtime).setCwd(cwd))
            .build();
    try {
      var response = localTurn.exchange(request, Duration.ofSeconds(15)).get(15, TimeUnit.SECONDS);
      if (!response.getErrorCode().isEmpty()
          || !request.getRequestId().equals(response.getRequestId())
          || !response.getRunId().isEmpty()
          || response.getCapabilitiesCount() != 0
          || !response.hasModels()) {
        throw EnvironmentHostQueries.unavailable("Local model listing failed");
      }
      LocalModelList models = response.getModels();
      if (models.getKind() == LocalModelList.Kind.KIND_UNSPECIFIED
          || models.getKind() == LocalModelList.Kind.UNRECOGNIZED) {
        throw EnvironmentHostQueries.unavailable("Local model listing returned an invalid result");
      }
      return models;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw EnvironmentHostQueries.unavailable("Local model listing interrupted", interrupted);
    } catch (ExecutionException
        | TimeoutException
        | EnvironmentCapabilityBusyException
        | EnvironmentCapabilityUnavailableException failed) {
      throw EnvironmentHostQueries.unavailable("Local model listing failed", failed);
    }
  }

  LocalInventoryResult inventory(HostStamp stamp, String runtime, String cwd, String kind) {
    EnvironmentLocalTurnClient localTurn =
        daemons
            .localTurn(stamp.environmentId().value())
            .orElseThrow(
                () -> EnvironmentHostQueries.unavailable("Local inventory query is unavailable"));
    var identity = localTurn.routeIdentity();
    if (!stamp.environmentId().value().equals(identity.environmentId())
        || !stamp.daemonInstanceId().toString().equals(identity.daemonInstanceId())) {
      throw EnvironmentHostQueries.stale("Daemon instance changed during host preparation");
    }
    LocalTurnControl request =
        LocalTurnControl.newBuilder()
            .setRequestId(UUID.randomUUID().toString())
            .setInventory(
                LocalInventoryQuery.newBuilder().setRuntime(runtime).setCwd(cwd).setKind(kind))
            .build();
    try {
      var response = localTurn.exchange(request, Duration.ofSeconds(15)).get(15, TimeUnit.SECONDS);
      if (!response.getErrorCode().isEmpty()
          || !request.getRequestId().equals(response.getRequestId())
          || !response.getRunId().isEmpty()
          || response.getCapabilitiesCount() != 0
          || !response.hasInventory()) {
        throw EnvironmentHostQueries.unavailable("Local inventory query failed");
      }
      LocalInventoryResult inventory = response.getInventory();
      if (inventory.getKind() == LocalInventoryResult.Kind.KIND_UNSPECIFIED
          || inventory.getKind() == LocalInventoryResult.Kind.UNRECOGNIZED) {
        throw EnvironmentHostQueries.unavailable(
            "Local inventory query returned an invalid result");
      }
      return inventory;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw EnvironmentHostQueries.unavailable("Local inventory query interrupted", interrupted);
    } catch (ExecutionException
        | TimeoutException
        | EnvironmentCapabilityBusyException
        | EnvironmentCapabilityUnavailableException failed) {
      throw EnvironmentHostQueries.unavailable("Local inventory query failed", failed);
    }
  }

  private EnvironmentCapabilityResult invoke(
      HostStamp stamp,
      EnvironmentCapabilityId id,
      String arguments,
      Duration timeout,
      String imageTier) {
    var descriptor = EnvironmentCapabilityCatalog.require(id);
    UUID callId = UUID.randomUUID();
    var request =
        new EnvironmentCapabilityExecutionRequest(
            descriptor,
            new EnvironmentCapabilityCall(callId.toString(), arguments),
            timeout,
            null,
            null,
            imageTier);
    var terminal = new CompletableFuture<EnvironmentCapabilityResult>();
    var listener =
        new EnvironmentCapabilityExecutionListener() {
          @Override
          public void onPartial(EnvironmentCapabilityResult partial) {}

          @Override
          public void onComplete(EnvironmentCapabilityResult result) {
            terminal.complete(result);
          }

          @Override
          public void onError(Throwable error) {
            terminal.completeExceptionally(error);
          }

          @Override
          public void onExitConfirmed() {}
        };
    long started = System.nanoTime();
    EnvironmentCapabilityExecutionHandle handle;
    try {
      handle =
          daemons.invokeOnReadyInstance(
              stamp.environmentId(), stamp.daemonInstanceId(), request, listener);
    } catch (EnvironmentDaemonInstanceMismatchException changed) {
      throw EnvironmentHostQueries.stale("Environment Daemon instance changed");
    } catch (RuntimeException unavailable) {
      throw EnvironmentHostQueries.unavailable("Host capability is unavailable", unavailable);
    }
    if (handle == null) {
      throw EnvironmentHostQueries.unavailable("Host capability did not start");
    }
    try {
      EnvironmentCapabilityResult result =
          terminal.get(
              Math.max(0, timeout.toNanos() - (System.nanoTime() - started)), TimeUnit.NANOSECONDS);
      if (result == null || !callId.toString().equals(result.callId())) {
        throw EnvironmentHostQueries.unavailable("Host capability returned an invalid result");
      }
      return result;
    } catch (TimeoutException timeoutFailure) {
      handle.terminate(EnvironmentCapabilityTerminationCause.TIMED_OUT);
      throw EnvironmentHostQueries.unavailable("Host capability timed out", timeoutFailure);
    } catch (InterruptedException interrupted) {
      handle.terminate(EnvironmentCapabilityTerminationCause.CANCELLED);
      Thread.currentThread().interrupt();
      throw EnvironmentHostQueries.unavailable("Host capability interrupted", interrupted);
    } catch (ExecutionException failed) {
      throw EnvironmentHostQueries.unavailable("Host capability failed", failed.getCause());
    }
  }
}
