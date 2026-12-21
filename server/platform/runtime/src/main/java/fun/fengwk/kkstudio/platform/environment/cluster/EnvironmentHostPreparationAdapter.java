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
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalSkillsRequest;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalSkillsResult;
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
import java.util.Locale;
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
  private static final Pattern SKILLS_ERROR_CODE_PATTERN =
      Pattern.compile("^[A-Z][A-Z0-9_]{0,63}$");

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
      List<String> skillNames,
      List<String> builtinAgentsMdPaths,
      boolean skillsOnly) {
    var args = JsonNodeFactory.instance.objectNode().put("cwd", cwd).put("skillsOnly", skillsOnly);
    args.set("skillNames", HOST_CONTEXT_JSON.valueToTree(skillNames));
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
      if (context == null) {
        throw new IllegalArgumentException("Missing host context");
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
            .setTurnId(UUID.randomUUID().toString())
            .setRequestId(UUID.randomUUID().toString())
            .setProbe(LocalRuntimeProbe.newBuilder().addRuntimes(runtime))
            .build();
    try {
      var response = localTurn.exchange(request, Duration.ofSeconds(5)).get(5, TimeUnit.SECONDS);
      if (!response.getErrorCode().isEmpty()
          || !request.getTurnId().equals(response.getTurnId())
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
      if (!capability.getInstalled() || !capability.getSupported()) {
        return new RuntimeProbe.Unsupported();
      }
      if (capability.getVersion().isBlank()) {
        throw EnvironmentHostQueries.unavailable("Local runtime probe omitted its version");
      }
      return new RuntimeProbe.Available(
          capability.getVersion(),
          capability.getAnswer(),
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
              .setTurnId(UUID.randomUUID().toString())
              .setRequestId(UUID.randomUUID().toString())
              .setProbe(LocalRuntimeProbe.newBuilder().addAllRuntimes(runtimes))
              .build();
      LocalTurnResult response =
          localTurn.exchange(request, Duration.ofSeconds(15)).get(15, TimeUnit.SECONDS);
      if (!response.getErrorCode().isEmpty()
          || !request.getTurnId().equals(response.getTurnId())
          || !request.getRequestId().equals(response.getRequestId())
          || response.getCapabilitiesCount() != runtimes.size()
          || response.hasModels()
          || response.hasSkills()) {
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
                capability.getNativeAgent()));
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

  String executeSkills(HostStamp stamp, String requestJson, Duration timeout) {
    EnvironmentLocalTurnClient localTurn =
        daemons
            .localTurn(stamp.environmentId().value())
            .orElseThrow(
                () ->
                    DomainException.unavailable(
                        "SKILLS_UNAVAILABLE", "Skills management is unavailable"));
    var identity = localTurn.routeIdentity();
    if (!stamp.environmentId().value().equals(identity.environmentId())
        || !stamp.daemonInstanceId().toString().equals(identity.daemonInstanceId())) {
      throw EnvironmentHostQueries.stale("Daemon instance changed during host preparation");
    }
    String turnId = UUID.randomUUID().toString();
    String requestId = UUID.randomUUID().toString();
    LocalTurnControl request =
        LocalTurnControl.newBuilder()
            .setTurnId(turnId)
            .setRequestId(requestId)
            .setSkills(LocalSkillsRequest.newBuilder().setRequestJson(requestJson))
            .build();
    long deadline = System.nanoTime() + timeout.toNanos();
    try {
      LocalTurnResult response =
          localTurn
              .exchange(request, timeout)
              .get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
      if (!response.getErrorCode().isEmpty()) {
        throw skillsFailure(response.getErrorCode(), "Skills operation failed on the Environment");
      }
      if (!turnId.equals(response.getTurnId())
          || !requestId.equals(response.getRequestId())
          || response.getCapabilitiesCount() != 0
          || response.hasModels()
          || !response.hasSkills()) {
        throw DomainException.unavailable(
            "SKILLS_UNAVAILABLE", "Skills operation failed on the Environment");
      }
      LocalSkillsResult result = response.getSkills();
      if (!result.getErrorCode().isEmpty()) {
        throw skillsFailure(result.getErrorCode(), result.getErrorMessage());
      }
      if (result.getResultJson().isBlank()) {
        throw DomainException.unavailable(
            "SKILLS_UNAVAILABLE", "Skills operation returned no result");
      }
      return result.getResultJson();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw DomainException.unavailable(
          "SKILLS_UNAVAILABLE", "Skills operation interrupted", interrupted);
    } catch (TimeoutException failed) {
      throw DomainException.unavailable("SKILLS_TIMEOUT", "Skills operation timed out", failed);
    } catch (ExecutionException failed) {
      if (failed.getCause() instanceof TimeoutException) {
        throw DomainException.unavailable("SKILLS_TIMEOUT", "Skills operation timed out", failed);
      }
      throw DomainException.unavailable(
          "SKILLS_UNAVAILABLE", "Skills operation failed on the Environment", failed);
    } catch (EnvironmentCapabilityBusyException
        | EnvironmentCapabilityUnavailableException failed) {
      throw DomainException.unavailable(
          "SKILLS_UNAVAILABLE", "Skills operation failed on the Environment", failed);
    }
  }

  static DomainException skillsFailure(String code, String message) {
    String detail = message == null || message.isBlank() ? "Skills operation failed" : message;
    String normalized = code == null ? "" : code.trim().toUpperCase(Locale.ROOT);
    if (!SKILLS_ERROR_CODE_PATTERN.matcher(normalized).matches()) {
      return DomainException.conflict("SKILLS_OPERATION_FAILED", detail);
    }
    return switch (normalized) {
      case "VALIDATION",
          "VALIDATION_FAILED",
          "INVALID_REQUEST",
          "INVALID_ARGUMENT",
          "SKILLS_VALIDATION_FAILED",
          "REPOSITORY_INVALID",
          "REF_INVALID",
          "CARD_INVALID" -> DomainException.validation("skills", detail);
      case "NOT_FOUND",
          "SKILLS_NOT_FOUND",
          "CARD_NOT_FOUND",
          "REF_NOT_FOUND",
          "SKILL_NOT_FOUND" -> DomainException.notFound("skills", detail);
      case "UNAVAILABLE",
          "SKILLS_UNAVAILABLE",
          "SKILLS_TIMEOUT",
          "SOURCE_UNAVAILABLE",
          "SOURCE_TIMEOUT",
          "CANCELED" -> DomainException.unavailable(normalized, detail);
      case "IN_USE", "SKILL_IN_USE" -> DomainException.inUse("skill", detail);
      case "INTERNAL" -> DomainException.upstream("skills", detail);
      default -> DomainException.conflict(normalized, detail);
    };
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
          || !response.getTurnId().isEmpty()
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
          || !response.getTurnId().isEmpty()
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
