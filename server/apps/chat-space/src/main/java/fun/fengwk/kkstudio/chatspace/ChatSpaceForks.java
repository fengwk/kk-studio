package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.chatspace.ChatSpaceCreations.Reservation;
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
  private final ChatSpaceCreations creations;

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
      ThreadOperationAdmission threadOperations,
      ChatSpaceCreations creations) {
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
    this.creations = creations;
  }

  public record Request(
      Long sourceSessionId,
      Long sourceThreadId,
      Long turnEndEntryId,
      String title,
      Long environmentId,
      @Nullable String cwd,
      WorkspaceMode workspaceMode,
      @Nullable Long groupId) {
    String hash(String name) {
      String path = Objects.toString(cwd, "");
      return Sha256.hex(
          (sourceSessionId
                  + ":"
                  + sourceThreadId
                  + ":"
                  + turnEndEntryId
                  + ":"
                  + environmentId
                  + ":"
                  + workspaceMode.name()
                  + ":"
                  + groupId
                  + ":"
                  + path.length()
                  + ":"
                  + path
                  + name)
              .getBytes(StandardCharsets.UTF_8));
    }
  }

  public record Created(Long sessionId, Long threadId) {}

  private record Admission(Reservation reservation, @Nullable Long head) {}

  private record Prepared(HostStamp stamp, @Nullable Checkout checkout) {}

  public Created create(Long actor, Long target, UUID key, Request request) {
    return create(actor, target, key, request, null);
  }

  /** The execution guard runs under product locks before reservation/replay and before commit. */
  Created create(
      Long actor, Long target, UUID key, Request request, @Nullable Runnable executionGuard) {
    ChatSpaceCreations.requireOutsideTransaction();
    if (request == null
        || key == null
        || actor == null
        || actor <= 0
        || target == null
        || target <= 0
        || request.sourceSessionId() == null
        || request.sourceSessionId() <= 0
        || request.sourceThreadId() == null
        || request.sourceThreadId() <= 0
        || request.turnEndEntryId() == null
        || request.turnEndEntryId() <= 0
        || request.environmentId() == null
        || request.environmentId() <= 0
        || (request.groupId() != null && request.groupId() <= 0)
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
    Long sourceSpace =
        access
            .visiblePlacement(actor, request.sourceSessionId())
            .orElseThrow(() -> DomainException.notFound("session"))
            .spaceId();
    Admission admission =
        Objects.requireNonNull(
            write.execute(
                status -> {
                  access.lockFork(
                      actor,
                      sourceSpace,
                      request.sourceSessionId(),
                      target,
                      request.environmentId());
                  if (executionGuard != null) {
                    executionGuard.run();
                  }
                  Reservation reservation =
                      creations.reserve(
                          target,
                          actor,
                          ChatSpaceCreations.Kind.FORK,
                          target,
                          key,
                          request.hash(name),
                          null);
                  if (!reservation.newlyReserved()) {
                    access
                        .visiblePlacement(actor, reservation.sessionId())
                        .filter(p -> target.equals(p.spaceId()))
                        .orElseThrow(() -> DomainException.notFound("session"));
                    return new Admission(reservation, null);
                  }
                  ThreadState source = requireValidSourceCut(request);
                  threadOperations.requireFree(request.sourceThreadId());
                  ChatSpaceGroups.resolve(jdbc, target, request.groupId());
                  return new Admission(reservation, source.headEntryId());
                }));
    Reservation reservation = admission.reservation();
    Long session = reservation.sessionId();
    Long thread = reservation.threadId();
    if (!reservation.newlyReserved()) {
      return new Created(session, thread);
    }
    Prepared prepared = prepare(reservation, request);
    try {
      write.executeWithoutResult(
          status -> {
            access.lockFork(
                actor, sourceSpace, request.sourceSessionId(), target, request.environmentId());
            threadOperations.requireFreeForBranch(request.sourceThreadId());
            if (!Objects.equals(admission.head(), requireValidSourceCut(request).headEntryId())) {
              throw DomainException.conflict(
                  HarnessConflictReason.TURN_HEAD_CHANGED.name(), "Fork source changed");
            }
            Long group = ChatSpaceGroups.resolve(jdbc, target, request.groupId());
            directories.requireCurrent(prepared.stamp());
            if (executionGuard != null) {
              executionGuard.run();
            }
            spaces.directoryChanged(target);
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
                  environment_id, cwd, workspace_mode, created_by_user_id)
              select :space, :group, coalesce(max(position) + 1, 0), :session, :environment,
                  :cwd, :mode, :actor
              from chat_space_session where space_id = :space and group_id = :group
              """)
                        .param("space", target)
                        .param("group", group)
                        .param("session", id)
                        .param("environment", request.environmentId())
                        .param("cwd", request.cwd())
                        .param("mode", request.workspaceMode().name())
                        .param("actor", actor)
                        .update());
            if (request.workspaceMode() == WorkspaceMode.MANAGED) {
              Checkout checkout = Objects.requireNonNull(prepared.checkout(), "prepared checkout");
              ChatSpaceSessionCreation.insertManagedThreadWorkspace(
                  jdbc, session, thread, checkout.directory(), checkout.commit());
            }
            creations.markAccepted(reservation);
          });
    } catch (DomainException failure) {
      if (request.workspaceMode() == WorkspaceMode.EXISTING) {
        abort(reservation, failure);
      }
      throw failure;
    }
    return new Created(session, thread);
  }

  private ThreadState requireValidSourceCut(Request request) {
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
    return source;
  }

  private Prepared prepare(Reservation reservation, Request request) {
    HostStamp stamp;
    HostWorkspace workspace;
    try {
      creations.requireOwned(reservation);
      if (request.workspaceMode() == WorkspaceMode.EXISTING) {
        return new Prepared(
            directories.requireDirectory(request.environmentId(), request.cwd()), null);
      }
      stamp =
          hostQueries
              .ready(EnvironmentId.of(request.environmentId()))
              .orElseThrow(
                  () -> DomainException.conflict("ENVIRONMENT_OFFLINE", "Environment is offline"));
      workspace = hostWorkspaces.getIfAvailable();
      if (workspace == null || !workspace.available(stamp)) {
        throw EnvironmentHostQueries.unavailable("Managed workspace is not supported by this host");
      }
    } catch (RuntimeException failure) {
      abort(reservation, failure);
      throw failure;
    }
    Checkout checkout =
        ChatSpaceSessionCreation.prepareCheckout(
            workspace,
            new HostWorkspace.Target(stamp, reservation.sessionId(), reservation.threadId()),
            null,
            () -> creations.requireOwned(reservation));
    if (checkout.directory() == null
        || checkout.directory().isBlank()
        || checkout.commit() == null
        || checkout.commit().isBlank()) {
      throw EnvironmentHostQueries.unavailable("Workspace preparation was incomplete");
    }
    return new Prepared(stamp, checkout);
  }

  private void abort(Reservation reservation, RuntimeException failure) {
    try {
      write.executeWithoutResult(status -> creations.markAborted(reservation));
    } catch (RuntimeException abortFailure) {
      failure.addSuppressed(abortFailure);
    }
  }
}
