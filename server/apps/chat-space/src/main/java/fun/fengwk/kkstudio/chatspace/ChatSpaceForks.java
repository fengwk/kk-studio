package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.session.Names;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Checkout;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.SessionDirectoryProbe;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Authorizes both sides of a Fork; host preparation never holds database locks. */
@Service
public class ChatSpaceForks {
  private final SpaceAccess access;
  private final ChatSpaceService spaces;
  private final SessionDirectoryProbe directories;
  private final HarnessCommandAcceptanceOrchestrator acceptance;
  private final ThreadOperationAdmission threadOperations;
  private final JdbcClient jdbc;
  private final TransactionTemplate write;
  private final EnvironmentHostQueries hostQueries;
  private final ObjectProvider<HostWorkspace> hostWorkspaces;
  private final HarnessRuntime harness;

  public ChatSpaceForks(
      SpaceAccess access,
      ChatSpaceService spaces,
      SessionDirectoryProbe directories,
      HarnessCommandAcceptanceOrchestrator acceptance,
      JdbcClient jdbc,
      PlatformTransactionManager transactions,
      EnvironmentHostQueries hostQueries,
      ObjectProvider<HostWorkspace> hostWorkspaces,
      HarnessRuntime harness,
      ThreadOperationAdmission threadOperations) {
    this.access = access;
    this.spaces = spaces;
    this.directories = directories;
    this.acceptance = acceptance;
    this.threadOperations = threadOperations;
    this.jdbc = jdbc;
    this.write = new TransactionTemplate(transactions);
    this.write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.hostQueries = hostQueries;
    this.hostWorkspaces = hostWorkspaces;
    this.harness = harness;
  }

  public record Request(
      UUID sourceSessionId,
      UUID sourceThreadId,
      UUID turnEndEntryId,
      String title,
      UUID environmentId,
      @Nullable String cwd,
      WorkspaceMode workspaceMode,
      @Nullable UUID groupId) {}

  public record Created(UUID sessionId, UUID threadId, String treeVersion) {}

  private record Receipt(String requestHash, long createdTreeVersion) {}

  private record Prepared(@Nullable HostStamp stamp, @Nullable Checkout checkout) {}

  public Created create(UUID actor, UUID target, UUID key, Request request) {
    if (request == null
        || key == null
        || request.sourceSessionId() == null
        || request.sourceThreadId() == null
        || request.turnEndEntryId() == null
        || request.environmentId() == null
        || request.workspaceMode() == null
        || request.title() == null) {
      throw DomainException.validationReason(
          "INVALID_ARGUMENT", "Fork source, title and target placement are required");
    }
    if (request.workspaceMode() == WorkspaceMode.MANAGED && request.cwd() != null) {
      throw DomainException.validation("cwd", "MANAGED forks do not accept a directory");
    }
    if (request.workspaceMode() == WorkspaceMode.EXISTING
        && (request.cwd() == null || request.cwd().isBlank())) {
      throw DomainException.validation("cwd", "EXISTING forks require a directory");
    }
    String name;
    try {
      name = Names.normalize(request.title());
    } catch (IllegalArgumentException invalid) {
      throw DomainException.validation("title", invalid.getMessage());
    }
    UUID sourceSpace =
        access
            .visiblePlacement(actor, request.sourceSessionId())
            .orElseThrow(() -> DomainException.notFound("session"))
            .spaceId();
    if (spaces.requireMember(actor, target).archivedAt() != null) {
      throw SpaceAccess.spaceArchived();
    }
    if (!access.canUseEnv(actor, request.environmentId(), target)) {
      throw DomainException.notFound("environment");
    }
    String creation = actor + ":" + target + ":" + key;
    UUID session =
        UUID.nameUUIDFromBytes(("chat-space-fork:" + creation).getBytes(StandardCharsets.UTF_8));
    UUID thread =
        UUID.nameUUIDFromBytes(
            ("chat-space-fork-main:" + creation).getBytes(StandardCharsets.UTF_8));
    String hash =
        Sha256.hex(
            (request.sourceSessionId()
                    + "\n"
                    + request.sourceThreadId()
                    + "\n"
                    + request.turnEndEntryId()
                    + "\n"
                    + request.environmentId()
                    + "\n"
                    + request.workspaceMode().name()
                    + "\n"
                    + Objects.toString(request.cwd(), "")
                    + "\n"
                    + (request.groupId() == null ? "-" : request.groupId())
                    + "\n"
                    + name)
                .getBytes(StandardCharsets.UTF_8));
    var early =
        write.execute(
            status -> {
              access.lockFork(
                  actor, sourceSpace, request.sourceSessionId(), target, request.environmentId());
              var replay = receipt(target, session);
              if (replay.isPresent()) {
                if (!hash.equals(replay.get().requestHash())) {
                  throw DomainException.conflict(
                      "IDEMPOTENCY_KEY_REUSED",
                      "Creation key already used for a different request");
                }
                return Optional.of(
                    new Created(session, thread, Long.toString(replay.get().createdTreeVersion())));
              }
              requireValidSourceCut(request);
              threadOperations.requireFree(request.sourceThreadId());
              requireGroup(target, request.groupId());
              return Optional.<Created>empty();
            });
    if (early.isPresent()) {
      return early.get();
    }
    Prepared prepared = prepare(target, session, thread, request);
    return Objects.requireNonNull(
        write.execute(
            status -> {
              access.lockFork(
                  actor, sourceSpace, request.sourceSessionId(), target, request.environmentId());
              var replay = receipt(target, session);
              if (replay.isPresent()) {
                if (!hash.equals(replay.get().requestHash())) {
                  throw DomainException.conflict(
                      "IDEMPOTENCY_KEY_REUSED",
                      "Creation key already used for a different request");
                }
                return new Created(
                    session, thread, Long.toString(replay.get().createdTreeVersion()));
              }
              threadOperations.requireFreeForBranch(request.sourceThreadId());
              if (prepared.stamp() == null) {
                throw DomainException.notFound("session");
              }
              requireGroup(target, request.groupId());
              directories.requireCurrent(prepared.stamp());
              long version = spaces.advanceTree(target);
              acceptance.createForkedSession(
                  session,
                  thread,
                  name,
                  request.sourceSessionId(),
                  request.sourceThreadId(),
                  request.turnEndEntryId(),
                  id ->
                      jdbc.sql(
                              """
              insert into chat_space_session (space_id, group_id, position, session_id,
                  environment_id, cwd, workspace_mode, created_by_user_id, request_hash, created_tree_version)
              select :space, :group, coalesce(max(position) + 1, 0), :session, :environment,
                  :cwd, :mode, :actor, :hash, :version
              from chat_space_session where space_id = :space and group_id is not distinct from :group
              """)
                          .param("space", target)
                          .param("group", request.groupId())
                          .param("session", id)
                          .param("environment", request.environmentId())
                          .param("cwd", request.cwd())
                          .param("mode", request.workspaceMode().name())
                          .param("actor", actor)
                          .param("hash", hash)
                          .param("version", version)
                          .update());
              if (request.workspaceMode() == WorkspaceMode.MANAGED) {
                HostWorkspace.Checkout checkout =
                    Objects.requireNonNull(prepared.checkout(), "prepared checkout");
                ChatSpaceSessionCreation.insertManagedThreadWorkspace(
                    jdbc, session, thread, checkout.directory(), checkout.commit());
              }
              return new Created(session, thread, Long.toString(version));
            }));
  }

  private void requireValidSourceCut(Request request) {
    ThreadState source =
        harness
            .findThreadState(request.sourceThreadId())
            .orElseThrow(() -> DomainException.notFound("thread"));
    if (!request.sourceSessionId().equals(source.sessionId())
        || source.kind() != ThreadKind.USER
        || source.parentThreadId() != null
        || !source.id().equals(source.rootThreadId())) {
      throw DomainException.notFound("thread");
    }
    if (!harness.isTurnEndOnPath(request.sourceThreadId(), request.turnEndEntryId())) {
      throw DomainException.conflict(
          HarnessConflictReason.INVALID_TURN_END.name(),
          "Fork cut is not a TURN_END on the source path");
    }
  }

  private Prepared prepare(UUID target, UUID session, UUID thread, Request request) {
    if (receipt(target, session).isPresent()) {
      return new Prepared(null, null);
    }
    if (request.workspaceMode() == WorkspaceMode.EXISTING) {
      return new Prepared(
          directories.requireDirectory(request.environmentId(), request.cwd()), null);
    }
    HostStamp stamp =
        hostQueries
            .ready(EnvironmentId.of(request.environmentId()))
            .orElseThrow(
                () -> DomainException.conflict("ENVIRONMENT_OFFLINE", "Environment is offline"));
    HostWorkspace workspace = hostWorkspaces.getIfAvailable();
    if (workspace == null || !workspace.available(stamp)) {
      throw EnvironmentHostQueries.unavailable("Managed workspace is not supported by this host");
    }
    HostWorkspace.Checkout checkout =
        workspace.prepare(new HostWorkspace.Target(stamp, session, thread));
    if (checkout.directory() == null
        || checkout.directory().isBlank()
        || checkout.commit() == null
        || checkout.commit().isBlank()) {
      throw EnvironmentHostQueries.unavailable("Workspace preparation was incomplete");
    }
    return new Prepared(stamp, checkout);
  }

  private void requireGroup(UUID space, @Nullable UUID groupId) {
    if (groupId == null) {
      return;
    }
    if (jdbc.sql("select id from chat_space_group where space_id = :space and id = :group")
        .param("space", space)
        .param("group", groupId)
        .query(UUID.class)
        .optional()
        .isEmpty()) {
      throw DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Target group was not found");
    }
  }

  private Optional<Receipt> receipt(UUID space, UUID session) {
    return jdbc.sql(
            """
        select request_hash, created_tree_version from chat_space_session
        where space_id = :space and session_id = :session
        """)
        .param("space", space)
        .param("session", session)
        .query(Receipt.class)
        .optional();
  }
}
