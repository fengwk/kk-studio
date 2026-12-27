package fun.fengwk.kkstudio.platform.environment.cluster;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCall;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTerminationCause;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonInstanceMismatchException;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** Local owner execution of internal host.workspace operations against the exact READY Daemon. */
final class EnvironmentHostWorkspaceAdapter {

  static final Duration AVAILABLE_TIMEOUT = Duration.ofSeconds(10);
  static final Duration QUERY_TIMEOUT = Duration.ofSeconds(15);
  static final Duration WRITE_TIMEOUT = Duration.ofSeconds(25);

  private static final JsonMapper JSON =
      JsonValues.strictBuilder(JsonMapper.builder())
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .build();
  private static final Pattern COMMIT = Pattern.compile("^(?:[0-9a-f]{40}|[0-9a-f]{64})$");
  private static final Pattern REASON = Pattern.compile("^[A-Z0-9_]{1,64}$");
  private static final Set<String> CHANGE_KINDS =
      Set.of("ADDED", "MODIFIED", "DELETED", "TYPE_CHANGED");
  private static final int MAX_RELATIVE_PATH_LENGTH = 4096;

  private final EnvironmentDaemonServer daemons;

  EnvironmentHostWorkspaceAdapter(EnvironmentDaemonServer daemons) {
    this.daemons = daemons;
  }

  boolean available(HostStamp stamp) {
    requireStamp(stamp);
    EnvironmentCapabilityResult result;
    try {
      result = invoke(stamp, args("AVAILABLE"), AVAILABLE_TIMEOUT);
    } catch (DomainException unavailable) {
      return false;
    }
    if (result.error()) {
      return false;
    }
    try {
      JsonNode body = objectDetails(result, Set.of("available", "reason"));
      JsonNode available = body.get("available");
      JsonNode reason = body.get("reason");
      if (available == null || !available.isBoolean()) {
        throw invalidResponse();
      }
      if (reason != null
          && !reason.isNull()
          && (!reason.isString() || reason.stringValue().length() > 64)) {
        throw invalidResponse();
      }
      return available.booleanValue();
    } catch (RuntimeException malformed) {
      return false;
    }
  }

  HostWorkspace.Checkout prepare(HostWorkspace.Target target) {
    requireTarget(target);
    EnvironmentCapabilityResult result =
        invoke(stamp(target), targetArgs("PREPARE", target), WRITE_TIMEOUT);
    if (result.error()) {
      throw mapDaemonError(result);
    }
    return checkout(result);
  }

  HostWorkspace.Checkout fork(HostWorkspace.Target target, String commit) {
    requireTarget(target);
    requireCommit(commit);
    ObjectNode args = targetArgs("FORK", target).put("commit", commit);
    EnvironmentCapabilityResult result = invoke(stamp(target), args, WRITE_TIMEOUT);
    if (result.error()) {
      throw mapDaemonError(result);
    }
    return checkout(result);
  }

  HostWorkspace.Status inspect(HostWorkspace.Target target) {
    requireTarget(target);
    EnvironmentCapabilityResult result =
        invoke(stamp(target), targetArgs("INSPECT", target), QUERY_TIMEOUT);
    if (result.error()) {
      throw mapDaemonError(result);
    }
    try {
      JsonNode body = objectDetails(result, Set.of("directory", "commit", "unavailableReason"));
      String directory = requiredDirectory(body, "directory");
      String commit = nullableCommit(body.get("commit"));
      String reason = nullableReason(body.get("unavailableReason"));
      if (commit == null && reason == null) {
        throw invalidResponse();
      }
      return new HostWorkspace.Status(directory, commit, reason);
    } catch (DomainException failure) {
      throw failure;
    } catch (RuntimeException malformed) {
      throw invalidResponse(malformed);
    }
  }

  String snapshot(HostWorkspace.Target target, UUID operationId) {
    requireTarget(target);
    requireUuid(operationId);
    ObjectNode args = targetArgs("SNAPSHOT", target).put("operationId", operationId.toString());
    EnvironmentCapabilityResult result = invoke(stamp(target), args, WRITE_TIMEOUT);
    if (result.error()) {
      throw mapDaemonError(result);
    }
    return requiredCommitPayload(result);
  }

  String rebuild(HostWorkspace.Target target) {
    requireTarget(target);
    EnvironmentCapabilityResult result =
        invoke(stamp(target), targetArgs("REBUILD", target), WRITE_TIMEOUT);
    if (result.error()) {
      throw mapDaemonError(result);
    }
    return requiredCommitPayload(result);
  }

  String mergeBase(HostStamp host, UUID sessionId, String source, String target) {
    requireStamp(host);
    requireUuid(sessionId);
    requireCommit(source);
    requireCommit(target);
    ObjectNode args =
        args("MERGE_BASE")
            .put("sessionId", sessionId.toString())
            .put("source", source)
            .put("target", target);
    EnvironmentCapabilityResult result = invoke(host, args, QUERY_TIMEOUT);
    if (result.error()) {
      throw mapDaemonError(result);
    }
    try {
      JsonNode body = objectDetails(result, Set.of("commit"));
      JsonNode commit = body.get("commit");
      if (commit == null || commit.isNull()) {
        return null;
      }
      if (!commit.isString()) {
        throw invalidResponse();
      }
      String value = commit.stringValue();
      if (value.isEmpty()) {
        return null;
      }
      if (!COMMIT.matcher(value).matches()) {
        throw invalidResponse();
      }
      return value;
    } catch (DomainException failure) {
      throw failure;
    } catch (RuntimeException malformed) {
      throw invalidResponse(malformed);
    }
  }

  List<HostWorkspace.Change> diff(HostStamp host, UUID sessionId, String from, String to) {
    requireStamp(host);
    requireUuid(sessionId);
    requireCommit(from);
    requireCommit(to);
    ObjectNode args =
        args("DIFF").put("sessionId", sessionId.toString()).put("from", from).put("to", to);
    EnvironmentCapabilityResult result = invoke(host, args, QUERY_TIMEOUT);
    if (result.error()) {
      throw mapDaemonError(result);
    }
    try {
      JsonNode body = objectDetails(result, Set.of("changes"));
      JsonNode changes = body.get("changes");
      if (changes == null
          || !changes.isArray()
          || changes.size() > HostWorkspace.MAX_DIFF_CHANGES) {
        throw invalidResponse();
      }
      List<HostWorkspace.Change> parsed = new ArrayList<>(changes.size());
      for (JsonNode entry : changes) {
        if (!entry.isObject()) {
          throw invalidResponse();
        }
        var names = entry.propertyNames();
        if (names.size() != 2 || !Set.of("path", "kind").containsAll(names)) {
          throw invalidResponse();
        }
        String path = requiredText(entry, "path");
        String kind = requiredText(entry, "kind");
        if (!validRelativePath(path) || !CHANGE_KINDS.contains(kind)) {
          throw invalidResponse();
        }
        parsed.add(new HostWorkspace.Change(path, kind));
      }
      return List.copyOf(parsed);
    } catch (DomainException failure) {
      throw failure;
    } catch (RuntimeException malformed) {
      throw invalidResponse(malformed);
    }
  }

  byte[] read(HostStamp host, UUID sessionId, String commit, String path, int maxBytes) {
    requireStamp(host);
    requireUuid(sessionId);
    requireCommit(commit);
    requireRead(path, maxBytes);
    ObjectNode args =
        args("READ")
            .put("sessionId", sessionId.toString())
            .put("commit", commit)
            .put("filePath", path)
            .put("maxBytes", maxBytes);
    EnvironmentCapabilityResult result = invoke(host, args, QUERY_TIMEOUT);
    if (result.error()) {
      throw mapDaemonError(result);
    }
    try {
      JsonNode body = objectDetails(result, Set.of("size", "data"));
      JsonNode sizeNode = body.get("size");
      String encoded = requiredText(body, "data");
      if (sizeNode == null
          || !sizeNode.isIntegralNumber()
          || !sizeNode.canConvertToInt()
          || sizeNode.intValue() < 0
          || sizeNode.intValue() > maxBytes) {
        throw invalidResponse();
      }
      byte[] bytes = Base64.getDecoder().decode(encoded);
      if (bytes.length != sizeNode.intValue() || bytes.length > maxBytes) {
        throw invalidResponse();
      }
      return bytes;
    } catch (DomainException failure) {
      throw failure;
    } catch (RuntimeException malformed) {
      throw invalidResponse(malformed);
    }
  }

  static HostStamp requireStamp(HostStamp stamp) {
    if (stamp == null || stamp.environmentId() == null || stamp.daemonInstanceId() == null) {
      throw DomainException.validation("host", "A READY host stamp is required");
    }
    return stamp;
  }

  static HostWorkspace.Target requireTarget(HostWorkspace.Target target) {
    if (target == null
        || target.host() == null
        || target.sessionId() == null
        || target.threadId() == null) {
      throw DomainException.validation("target", "Workspace session and thread are required");
    }
    requireStamp(target.host());
    return target;
  }

  static UUID requireUuid(UUID value) {
    if (value == null) {
      throw DomainException.validation("id", "A canonical UUID is required");
    }
    return value;
  }

  static String requireCommit(String commit) {
    if (commit == null || !COMMIT.matcher(commit).matches()) {
      throw DomainException.validation("commit", "Expected a full lowercase hexadecimal commit ID");
    }
    return commit;
  }

  static void requireRead(String path, int maxBytes) {
    if (!validRelativePath(path) || maxBytes <= 0 || maxBytes > HostWorkspace.MAX_READ_BYTES) {
      throw DomainException.validation(
          "read", "Expected a relative file path and bounded positive maxBytes");
    }
  }

  static DomainException mapDaemonError(EnvironmentCapabilityResult result) {
    String code = null;
    try {
      JsonNode details = JsonValues.readTree(result.detailsJson());
      if (details != null && details.isObject() && details.path("code").isString()) {
        code = details.path("code").stringValue();
      }
    } catch (RuntimeException ignored) {
      // Fall through to the stable generic workspace failure below.
    }
    return errorForCode(code);
  }

  static DomainException errorForCode(String code) {
    if (code == null) {
      return DomainException.unavailable(
          HostWorkspace.WORKSPACE_UNAVAILABLE,
          "Workspace operation failed on the selected Environment");
    }
    return switch (code) {
      case "INVALID_ARGUMENT", "validation" -> DomainException.validation(
          "workspace", "Invalid workspace arguments");
      case HostWorkspace.WORKSPACE_COMMIT_UNAVAILABLE -> DomainException.conflict(
          HostWorkspace.WORKSPACE_COMMIT_UNAVAILABLE,
          "Workspace commit is unavailable on the selected Environment");
      case HostWorkspace.WORKSPACE_UNHEALTHY -> DomainException.conflict(
          HostWorkspace.WORKSPACE_UNHEALTHY, "Managed workspace is unhealthy on this Environment");
      case HostWorkspace.WORKSPACE_CONFLICT -> DomainException.conflict(
          HostWorkspace.WORKSPACE_CONFLICT, "Workspace target conflicts with existing state");
      case HostWorkspace.WORKSPACE_UNSAFE_CONTENT -> DomainException.conflict(
          HostWorkspace.WORKSPACE_UNSAFE_CONTENT, "Workspace content cannot be processed safely");
      case HostWorkspace.WORKSPACE_TOO_LARGE -> DomainException.conflict(
          HostWorkspace.WORKSPACE_TOO_LARGE, "Workspace result exceeds the size limit");
      case HostWorkspace.WORKSPACE_GIT_UNAVAILABLE -> DomainException.unavailable(
          HostWorkspace.WORKSPACE_GIT_UNAVAILABLE,
          "Git is unavailable on the selected Environment");
      case EnvironmentHostQueries.HOST_PREPARATION_STALE -> EnvironmentHostQueries.stale(
          "Prepared Environment host is no longer current");
      case EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE -> EnvironmentHostQueries
          .unavailable("Selected Environment host is unavailable");
      default -> DomainException.unavailable(
          HostWorkspace.WORKSPACE_UNAVAILABLE,
          "Workspace operation failed on the selected Environment");
    };
  }

  private HostWorkspace.Checkout checkout(EnvironmentCapabilityResult result) {
    try {
      JsonNode body = objectDetails(result, Set.of("directory", "commit"));
      String directory = requiredDirectory(body, "directory");
      JsonNode commitNode = body.get("commit");
      String commit = commitNode != null && commitNode.isString() ? commitNode.stringValue() : "";
      if (commit.isEmpty()) {
        throw DomainException.conflict(
            HostWorkspace.WORKSPACE_COMMIT_UNAVAILABLE, "Workspace commit is unavailable");
      }
      if (!COMMIT.matcher(commit).matches()) {
        throw invalidResponse();
      }
      return new HostWorkspace.Checkout(directory, commit);
    } catch (DomainException failure) {
      throw failure;
    } catch (RuntimeException malformed) {
      throw invalidResponse(malformed);
    }
  }

  private String requiredCommitPayload(EnvironmentCapabilityResult result) {
    try {
      JsonNode body = objectDetails(result, Set.of("commit"));
      JsonNode commitNode = body.get("commit");
      if (commitNode == null || commitNode.isNull()) {
        throw DomainException.conflict(
            HostWorkspace.WORKSPACE_COMMIT_UNAVAILABLE, "Workspace commit is unavailable");
      }
      String commit = requiredText(body, "commit");
      if (!COMMIT.matcher(commit).matches()) {
        throw invalidResponse();
      }
      return commit;
    } catch (DomainException failure) {
      throw failure;
    } catch (RuntimeException malformed) {
      throw invalidResponse(malformed);
    }
  }

  private static JsonNode objectDetails(EnvironmentCapabilityResult result, Set<String> allowed)
      throws JacksonException {
    if (result.detailsJson() == null
        || result.detailsJson().getBytes(StandardCharsets.UTF_8).length > 1024 * 1024) {
      throw invalidResponse();
    }
    JsonNode body = JSON.readTree(result.detailsJson());
    if (body == null || !body.isObject()) {
      throw invalidResponse();
    }
    for (String name : body.propertyNames()) {
      if (!allowed.contains(name)) {
        throw invalidResponse();
      }
    }
    return body;
  }

  private static String requiredText(JsonNode body, String name) {
    JsonNode value = body.get(name);
    if (value == null || !value.isString()) {
      throw invalidResponse();
    }
    return value.stringValue();
  }

  private static String requiredDirectory(JsonNode body, String name) {
    String directory = requiredText(body, name);
    boolean absolute =
        DaemonWorkdirSyntax.isAbsolutePath(directory, DaemonOperatingSystem.LINUX)
            || DaemonWorkdirSyntax.isAbsolutePath(directory, DaemonOperatingSystem.WINDOWS);
    if (directory.isBlank()
        || directory.length() > 4096
        || directory.codePoints().anyMatch(Character::isISOControl)
        || !absolute) {
      throw invalidResponse();
    }
    return directory;
  }

  private static String nullableCommit(JsonNode value) {
    if (value == null || value.isNull()) {
      return null;
    }
    if (!value.isString()) {
      throw invalidResponse();
    }
    String commit = value.stringValue();
    if (commit.isEmpty()) {
      return null;
    }
    if (!COMMIT.matcher(commit).matches()) {
      throw invalidResponse();
    }
    return commit;
  }

  private static String nullableReason(JsonNode value) {
    if (value == null || value.isNull()) {
      return null;
    }
    if (!value.isString() || !REASON.matcher(value.stringValue()).matches()) {
      throw invalidResponse();
    }
    return value.stringValue();
  }

  private static boolean validRelativePath(String path) {
    return path != null
        && !path.isBlank()
        && path.length() <= MAX_RELATIVE_PATH_LENGTH
        && path.codePoints().noneMatch(Character::isISOControl)
        && !path.startsWith("/")
        && !path.startsWith("\\")
        && !path.equals(".")
        && !path.equals("..")
        && !path.startsWith("./")
        && !path.startsWith("../")
        && !path.contains("/../")
        && !path.endsWith("/..")
        && !path.contains("//")
        && !path.contains("\0");
  }

  private static HostStamp stamp(HostWorkspace.Target target) {
    return target.host();
  }

  private static ObjectNode args(String op) {
    return JsonNodeFactory.instance.objectNode().put("op", op);
  }

  private static ObjectNode targetArgs(String op, HostWorkspace.Target target) {
    return args(op)
        .put("sessionId", target.sessionId().toString())
        .put("threadId", target.threadId().toString());
  }

  private static DomainException invalidResponse() {
    return DomainException.unavailable(
        HostWorkspace.WORKSPACE_UNAVAILABLE, "Workspace operation returned an invalid response");
  }

  private static DomainException invalidResponse(Throwable cause) {
    return DomainException.unavailable(
        HostWorkspace.WORKSPACE_UNAVAILABLE,
        "Workspace operation returned an invalid response",
        cause);
  }

  private EnvironmentCapabilityResult invoke(HostStamp stamp, ObjectNode args, Duration timeout) {
    var descriptor = EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.HOST_WORKSPACE);
    UUID callId = UUID.randomUUID();
    var request =
        new EnvironmentCapabilityExecutionRequest(
            descriptor,
            new EnvironmentCapabilityCall(callId.toString(), JsonValues.write(args)),
            timeout,
            null,
            null,
            null);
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
      throw EnvironmentHostQueries.unavailable(
          "Host workspace capability is unavailable", unavailable);
    }
    if (handle == null) {
      throw EnvironmentHostQueries.unavailable("Host workspace capability did not start");
    }
    try {
      EnvironmentCapabilityResult result =
          terminal.get(
              Math.max(0, timeout.toNanos() - (System.nanoTime() - started)), TimeUnit.NANOSECONDS);
      if (result == null || !callId.toString().equals(result.callId())) {
        throw invalidResponse();
      }
      return result;
    } catch (TimeoutException timeoutFailure) {
      handle.terminate(EnvironmentCapabilityTerminationCause.TIMED_OUT);
      throw EnvironmentHostQueries.unavailable(
          "Host workspace operation timed out", timeoutFailure);
    } catch (InterruptedException interrupted) {
      handle.terminate(EnvironmentCapabilityTerminationCause.CANCELLED);
      Thread.currentThread().interrupt();
      throw EnvironmentHostQueries.unavailable("Host workspace operation interrupted", interrupted);
    } catch (ExecutionException failed) {
      throw EnvironmentHostQueries.unavailable(
          "Host workspace operation failed", failed.getCause());
    }
  }
}
