package fun.fengwk.kkstudio.platform.environment.cluster;

import org.jspecify.annotations.Nullable;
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
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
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
  private static final Set<String> CHANGE_KINDS =
      Set.of("ADDED", "MODIFIED", "DELETED", "TYPE_CHANGED");
  static final Set<String> INSPECT_REASONS =
      Set.of(
          "NOT_PREPARED",
          "REPOSITORY_CORRUPT",
          "REPOSITORY_UNAVAILABLE",
          "UNSAFE_GIT_CONFIG",
          "UNSAFE_METADATA",
          "WORKTREE_OWNERSHIP_UNVERIFIED",
          "WORKTREE_GIT_FILE_MISSING",
          "WORKTREE_GIT_METADATA_UNSAFE",
          "THREAD_BRANCH_MISMATCH",
          "THREAD_BRANCH_MISSING");

  private static final Set<String> PROBE_FALSE_REASONS =
      Set.of(
          EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE,
          EnvironmentHostQueries.HOST_PREPARATION_STALE);
  private static final int MAX_RELATIVE_PATH_BYTES = 4096;

  private final EnvironmentDaemonServer daemons;

  EnvironmentHostWorkspaceAdapter(EnvironmentDaemonServer daemons) {
    this.daemons = daemons;
  }

  boolean available(HostStamp stamp) {
    requireStamp(stamp);
    EnvironmentCapabilityResult result;
    try {
      result = invoke(stamp, args("AVAILABLE"), AVAILABLE_TIMEOUT);
    } catch (DomainException failure) {
      if (failure.reason() != null && PROBE_FALSE_REASONS.contains(failure.reason())) {
        return false;
      }
      throw failure;
    }
    return Boolean.TRUE.equals(
        parseSuccess(
            result,
            Set.of("available"),
            body -> {
              JsonNode value = body.get("available");
              if (value == null || !value.isBoolean()) {
                throw invalidResponse();
              }
              return value.booleanValue();
            }));
  }

  HostWorkspace.Checkout prepare(HostWorkspace.Target target) {
    requireTarget(target);
    return checkedCheckout(
        parseSuccess(
            invoke(stamp(target), targetArgs("PREPARE", target), WRITE_TIMEOUT),
            Set.of("directory", "commit"),
            EnvironmentHostWorkspaceAdapter::checkoutBody));
  }

  HostWorkspace.Checkout fork(HostWorkspace.Target target, String commit) {
    requireTarget(target);
    requireCommit(commit);
    ObjectNode args = targetArgs("FORK", target).put("commit", commit);
    return checkedCheckout(
        parseSuccess(
            invoke(stamp(target), args, WRITE_TIMEOUT),
            Set.of("directory", "commit"),
            EnvironmentHostWorkspaceAdapter::checkoutBody));
  }

  HostWorkspace.Status inspect(HostWorkspace.Target target) {
    requireTarget(target);
    return checkedStatus(
        parseSuccess(
            invoke(stamp(target), targetArgs("INSPECT", target), QUERY_TIMEOUT),
            Set.of("directory", "commit", "unavailableReason"),
            body ->
                new HostWorkspace.Status(
                    requiredDirectory(body),
                    nullableCommit(body.get("commit")),
                    nullableReason(body.get("unavailableReason")))));
  }

  String snapshot(HostWorkspace.Target target, UUID operationId) {
    return snapshot(target, operationId, "SNAPSHOT");
  }

  String captureReadOnly(HostWorkspace.Target target, UUID operationId) {
    return snapshot(target, operationId, "CAPTURE_READ_ONLY");
  }

  private String snapshot(HostWorkspace.Target target, UUID operationId, String action) {
    requireTarget(target);
    requireUuid(operationId);
    ObjectNode args = targetArgs(action, target).put("operationId", operationId.toString());
    return requiredCommit(
        parseSuccess(
            invoke(stamp(target), args, WRITE_TIMEOUT),
            Set.of("commit"),
            EnvironmentHostWorkspaceAdapter::commitBody));
  }

  UUID armRebuild(HostWorkspace.Target target) {
    requireTarget(target);
    UUID ticket =
        parseSuccess(
            invoke(stamp(target), targetArgs("ARM_REBUILD", target), WRITE_TIMEOUT),
            Set.of("ticket"),
            body -> canonicalUuid(requiredText(body, "ticket")));
    return checkedTicket(ticket);
  }

  String rebuild(HostWorkspace.Target target, UUID ticket) {
    requireTarget(target);
    requireUuid(ticket);
    ObjectNode args = targetArgs("REBUILD", target).put("ticket", ticket.toString());
    return requiredCommit(
        parseSuccess(
            invoke(stamp(target), args, WRITE_TIMEOUT),
            Set.of("commit"),
            EnvironmentHostWorkspaceAdapter::commitBody));
  }

  void fenceRebuild(HostWorkspace.Target target) {
    requireTarget(target);
    parseSuccess(
        invoke(stamp(target), targetArgs("FENCE_REBUILD", target), WRITE_TIMEOUT),
        Set.of(),
        body -> null);
  }

  void deleteManaged(HostWorkspace.Target target, boolean lastSession) {
    requireTarget(target);
    parseSuccess(
        invoke(
            stamp(target),
            targetArgs("DELETE_MANAGED", target).put("lastSession", lastSession),
            WRITE_TIMEOUT),
        Set.of(),
        body -> null);
  }

  @Nullable String mergeBase(HostStamp host, Long sessionId, String source, String target) {
    requireStamp(host);
    requireId(sessionId);
    requireCommit(source);
    requireCommit(target);
    ObjectNode args =
        args("MERGE_BASE")
            .put("sessionId", sessionId.toString())
            .put("source", source)
            .put("target", target);
    return parseSuccess(
        invoke(host, args, QUERY_TIMEOUT),
        Set.of("commit"),
        body -> {
          JsonNode commit = body.get("commit");
          if (commit.isNull()) {
            return null;
          }
          if (commit.isString() && isCommit(commit.stringValue())) {
            return commit.stringValue();
          }
          throw invalidResponse();
        });
  }

  List<HostWorkspace.Change> diff(HostStamp host, Long sessionId, String from, String to) {
    requireStamp(host);
    requireId(sessionId);
    requireCommit(from);
    requireCommit(to);
    ObjectNode args =
        args("DIFF").put("sessionId", sessionId.toString()).put("from", from).put("to", to);
    return checkedChanges(
        parseSuccess(
            invoke(host, args, QUERY_TIMEOUT),
            Set.of("changes"),
            body -> {
              JsonNode changes = body.get("changes");
              if (changes == null || !changes.isArray()) {
                throw invalidResponse();
              }
              List<HostWorkspace.Change> parsed = new ArrayList<>(changes.size());
              for (JsonNode entry : changes) {
                if (!entry.isObject()
                    || entry.size() != 2
                    || !entry.propertyNames().containsAll(Set.of("path", "kind"))) {
                  throw invalidResponse();
                }
                parsed.add(
                    new HostWorkspace.Change(
                        requiredText(entry, "path"), requiredText(entry, "kind")));
              }
              return List.copyOf(parsed);
            }));
  }

  byte[] read(HostStamp host, Long sessionId, String commit, String path, int maxBytes) {
    requireStamp(host);
    requireId(sessionId);
    requireCommit(commit);
    requireRead(path, maxBytes);
    ObjectNode args =
        args("READ")
            .put("sessionId", sessionId.toString())
            .put("commit", commit)
            .put("filePath", path)
            .put("maxBytes", maxBytes);
    byte[] data =
        parseSuccess(
            invoke(host, args, QUERY_TIMEOUT),
            Set.of("size", "data"),
            body -> {
              JsonNode sizeNode = body.get("size");
              String encoded = requiredText(body, "data");
              if (sizeNode == null || !sizeNode.isIntegralNumber() || !sizeNode.canConvertToInt()) {
                throw invalidResponse();
              }
              int size = sizeNode.intValue();
              if (size < 0 || size > maxBytes) {
                throw invalidResponse();
              }
              final byte[] bytes;
              try {
                bytes = Base64.getDecoder().decode(encoded);
              } catch (IllegalArgumentException badBase64) {
                throw invalidResponse(badBase64);
              }
              if (bytes.length != size) {
                throw invalidResponse();
              }
              return bytes;
            });
    return checkedRead(data, maxBytes);
  }

  // Shared shape validators for local daemon details and remote NodeRpc responses.

  static HostWorkspace.Checkout checkedCheckout(HostWorkspace.Checkout checkout) {
    if (checkout == null || !validDirectory(checkout.directory()) || !isCommit(checkout.commit())) {
      throw invalidResponse();
    }
    return new HostWorkspace.Checkout(checkout.directory(), checkout.commit());
  }

  static HostWorkspace.Status checkedStatus(HostWorkspace.Status status) {
    if (status == null
        || !validDirectory(status.directory())
        || (status.commit() != null && !isCommit(status.commit()))
        || (status.unavailableReason() != null
            && !INSPECT_REASONS.contains(status.unavailableReason()))
        || (status.commit() == null && status.unavailableReason() == null)) {
      throw invalidResponse();
    }
    return status;
  }

  static List<HostWorkspace.Change> checkedChanges(List<HostWorkspace.Change> changes) {
    if (changes == null || changes.size() > HostWorkspace.MAX_DIFF_CHANGES) {
      throw invalidResponse();
    }
    for (HostWorkspace.Change change : changes) {
      if (change == null
          || !validRelativePath(change.path())
          || !CHANGE_KINDS.contains(change.kind())) {
        throw invalidResponse();
      }
    }
    return List.copyOf(changes);
  }

  static byte[] checkedRead(byte[] data, int maxBytes) {
    if (data == null || data.length > maxBytes) {
      throw invalidResponse();
    }
    return data.clone();
  }

  static String requiredCommit(EnvironmentNodeRpc.WorkspaceCommitResponse response) {
    if (response == null || !isCommit(response.commit())) {
      throw invalidResponse();
    }
    return response.commit();
  }

  static UUID checkedTicket(EnvironmentNodeRpc.WorkspaceTicketResponse response) {
    if (response == null) {
      throw invalidResponse();
    }
    return checkedTicket(response.ticket());
  }

  static UUID checkedTicket(UUID ticket) {
    if (ticket == null) {
      throw invalidResponse();
    }
    return ticket;
  }

  static void checkedFence(Boolean response) {
    if (!Boolean.TRUE.equals(response)) {
      throw invalidResponse();
    }
  }

  private static UUID canonicalUuid(String value) {
    final UUID parsed;
    try {
      parsed = UUID.fromString(value);
    } catch (IllegalArgumentException invalid) {
      throw invalidResponse();
    }
    if (!parsed.toString().equals(value)) {
      throw invalidResponse();
    }
    return parsed;
  }

  static @Nullable String checkedMergeBase(EnvironmentNodeRpc.WorkspaceMergeBaseResponse response) {
    if (response == null || response.commit() == null) {
      throw invalidResponse();
    }
    JsonNode node = response.commit();
    if (node.isNull()) {
      return null;
    }
    if (node.isString() && isCommit(node.stringValue())) {
      return node.stringValue();
    }
    throw invalidResponse();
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
    requireId(target.sessionId());
    requireId(target.threadId());
    requireStamp(target.host());
    return target;
  }

  static Long requireId(Long value) {
    if (value == null || value <= 0) {
      throw DomainException.validation("id", "A positive ID is required");
    }
    return value;
  }

  static UUID requireUuid(UUID value) {
    if (value == null) {
      throw DomainException.validation("id", "A canonical UUID is required");
    }
    return value;
  }

  static String requireCommit(String commit) {
    if (!isCommit(commit)) {
      throw DomainException.validation("commit", "Expected a full lowercase hexadecimal commit ID");
    }
    return commit;
  }

  static void requireRead(String path, int maxBytes) {
    if (!validRelativePath(path) || maxBytes <= 0 || maxBytes > HostWorkspace.MAX_READ_BYTES) {
      throw DomainException.validation(
          "read", "Expected a canonical relative path and bounded positive maxBytes");
    }
  }

  static boolean isCommit(String commit) {
    return commit != null && COMMIT.matcher(commit).matches();
  }

  static DomainException mapDaemonError(EnvironmentCapabilityResult result) {
    final JsonNode details;
    try {
      details = JSON.readTree(result.detailsJson());
    } catch (JacksonException malformed) {
      return invalidResponse(malformed);
    }
    String code =
        details != null && details.isObject() && details.path("code").isString()
            ? details.path("code").stringValue()
            : null;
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
      case HostWorkspace.WORKSPACE_MATERIAL_UNAVAILABLE -> DomainException.notFoundReason(
          HostWorkspace.WORKSPACE_MATERIAL_UNAVAILABLE,
          "Workspace material is unavailable at the specified commit");
      case HostWorkspace.WORKSPACE_REPOSITORY_CORRUPT -> DomainException.conflict(
          HostWorkspace.WORKSPACE_REPOSITORY_CORRUPT,
          "Workspace repository metadata is corrupt on the selected Environment");
      case HostWorkspace.WORKSPACE_UNHEALTHY -> DomainException.conflict(
          HostWorkspace.WORKSPACE_UNHEALTHY, "Managed workspace is unhealthy on this Environment");
      case HostWorkspace.WORKSPACE_REBUILD_TICKET -> DomainException.conflict(
          HostWorkspace.WORKSPACE_REBUILD_TICKET,
          "Workspace rebuild ticket is invalid, revoked or already used");
      case HostWorkspace.WORKSPACE_CLEANUP_UNCONFIRMED -> DomainException.conflict(
          HostWorkspace.WORKSPACE_CLEANUP_UNCONFIRMED,
          "Managed cleanup not confirmed; retain request for recheck");
      case HostWorkspace.WORKSPACE_CONFLICT -> DomainException.conflict(
          HostWorkspace.WORKSPACE_CONFLICT, "Workspace target conflicts with existing state");
      case HostWorkspace.WORKSPACE_UNSAFE_CONTENT -> DomainException.conflict(
          HostWorkspace.WORKSPACE_UNSAFE_CONTENT,
          "Workspace content or Git configuration is not safe");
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

  private static <T> T parseSuccess(
      EnvironmentCapabilityResult result, Set<String> expectedKeys, Function<JsonNode, T> parser) {
    if (result.error()) {
      throw mapDaemonError(result);
    }
    return parser.apply(objectDetails(result, expectedKeys));
  }

  private static JsonNode objectDetails(
      EnvironmentCapabilityResult result, Set<String> expectedKeys) {
    String json = result.detailsJson();
    if (json == null
        || json.getBytes(StandardCharsets.UTF_8).length
            > EnvironmentCapabilityResult.MAX_DETAILS_JSON_UTF8_BYTES
        || !result.contents().isEmpty()) {
      throw invalidResponse();
    }
    final JsonNode body;
    try {
      body = JSON.readTree(json);
    } catch (JacksonException malformed) {
      throw invalidResponse(malformed);
    }
    if (body == null
        || !body.isObject()
        || body.size() != expectedKeys.size()
        || !body.propertyNames().containsAll(expectedKeys)) {
      throw invalidResponse();
    }
    return body;
  }

  private static HostWorkspace.Checkout checkoutBody(JsonNode body) {
    return new HostWorkspace.Checkout(requiredDirectory(body), requiredText(body, "commit"));
  }

  private static String commitBody(JsonNode body) {
    return requiredText(body, "commit");
  }

  private static String requiredCommit(String commit) {
    if (!isCommit(commit)) {
      throw DomainException.conflict(
          HostWorkspace.WORKSPACE_COMMIT_UNAVAILABLE, "Workspace commit is unavailable");
    }
    return commit;
  }

  private static String requiredText(JsonNode body, String name) {
    JsonNode value = body.get(name);
    if (value == null || !value.isString()) {
      throw invalidResponse();
    }
    return value.stringValue();
  }

  private static String requiredDirectory(JsonNode body) {
    String directory = requiredText(body, "directory");
    if (!validDirectory(directory)) {
      throw invalidResponse();
    }
    return directory;
  }

  private static boolean validDirectory(String directory) {
    return directory != null
        && !directory.isBlank()
        && directory.length() <= 4096
        && directory.codePoints().noneMatch(Character::isISOControl)
        && (DaemonWorkdirSyntax.isAbsolutePath(directory, DaemonOperatingSystem.LINUX)
            || DaemonWorkdirSyntax.isAbsolutePath(directory, DaemonOperatingSystem.WINDOWS));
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
    if (!isCommit(commit)) {
      throw invalidResponse();
    }
    return commit;
  }

  private static String nullableReason(JsonNode value) {
    if (value == null || value.isNull()) {
      return null;
    }
    if (!value.isString()) {
      throw invalidResponse();
    }
    return value.stringValue();
  }

  /** Same canonical relative material path rule as Go coding.validWorkspaceRelativePath. */
  static boolean validRelativePath(String path) {
    if (path == null
        || path.isEmpty()
        || path.getBytes(StandardCharsets.UTF_8).length > MAX_RELATIVE_PATH_BYTES
        || path.startsWith("/")
        || path.indexOf('\\') >= 0
        || path.indexOf(':') >= 0
        || path.codePoints()
            .anyMatch(cp -> Character.isISOControl(cp) || (cp >= 0xD800 && cp <= 0xDFFF))) {
      return false;
    }
    String[] parts = path.split("/", -1);
    for (String part : parts) {
      if (part.isEmpty() || part.equals(".") || part.equals("..")) {
        return false;
      }
    }
    return !parts[0].equals(".git") && !sensitiveRelativePath(parts);
  }

  private static boolean sensitiveRelativePath(String[] parts) {
    for (int i = 0; i < parts.length - 1; i++) {
      String dir = parts[i].toLowerCase(Locale.ROOT);
      if (dir.equals(".ssh") || dir.equals(".aws") || dir.equals(".gnupg")) {
        return true;
      }
    }
    String base = parts[parts.length - 1].toLowerCase(Locale.ROOT);
    if (base.equals(".env") || base.startsWith(".env.")) {
      return true;
    }
    switch (base) {
      case ".netrc",
          ".npmrc",
          ".pypirc",
          "credentials",
          "credentials.json",
          "id_rsa",
          "id_dsa",
          "id_ecdsa",
          "id_ed25519":
        return true;
      default:
        for (String ext : List.of(".pem", ".key", ".p12", ".pfx")) {
          if (base.endsWith(ext)) {
            return true;
          }
        }
        return false;
    }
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
