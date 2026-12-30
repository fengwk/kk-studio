package fun.fengwk.kkstudio.studio;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.orchestration.SessionDeletionOrchestrator;

import java.util.List;
import java.util.function.Consumer;

/** Confirms the deletion scope inside the same transaction that removes the execution tree. */
@Service
public class BranchDeletion {
  private final ChatSpaceService spaces;
  private final HarnessPlacementQuery threads;
  private final SpaceRelations placements;
  private final SessionDeletionOrchestrator deletion;
  private final ChatSpaceThreadOperations operations;
  private final ChatSpaceRevocations targets;
  private final ChatSpaceCreations creations;
  private final ManagedWorkspaceCleanup cleanup;
  private final JdbcClient jdbc;

  public BranchDeletion(
      ChatSpaceService spaces,
      HarnessPlacementQuery threads,
      SpaceRelations placements,
      SessionDeletionOrchestrator deletion,
      ChatSpaceThreadOperations operations,
      ChatSpaceRevocations targets,
      ChatSpaceCreations creations,
      ManagedWorkspaceCleanup cleanup,
      JdbcClient jdbc) {
    this.spaces = spaces;
    this.threads = threads;
    this.placements = placements;
    this.deletion = deletion;
    this.operations = operations;
    this.targets = targets;
    this.creations = creations;
    this.cleanup = cleanup;
    this.jdbc = jdbc;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void delete(
      Long actor, Long spaceId, Long threadId, String confirmation, boolean lastBranch) {
    delete(
        actor,
        spaceId,
        threadId,
        () -> {},
        scope -> {
          if (lastBranch != scope.lastBranch()) {
            throw DomainException.conflict(
                "BRANCH_SCOPE_CHANGED", "Review the remaining branches before deleting");
          }
          if (!scope.name().equals(confirmation)) {
            throw DomainException.validation(
                "confirmation", "Enter the exact sessionName/branchName");
          }
        });
  }

  record Scope(String name, boolean lastBranch) {}

  private record Target(Long sessionId, SpaceRelations.Placement placement) {}

  private Target lockTarget(Long actor, Long spaceId, Long threadId) {
    ChatSpaceService.requireOwner(spaces.lockMember(actor, spaceId), actor);
    var root =
        threads.threadRoots(List.of(threadId)).stream()
            .filter(t -> t.kind() == ThreadKind.USER && threadId.equals(t.rootId()))
            .findFirst()
            .orElseThrow(() -> DomainException.notFound("thread"));
    Long sessionId = root.sessionId();
    var placement =
        placements
            .lockPlacement(spaceId, sessionId)
            .orElseThrow(() -> DomainException.notFound("thread"));
    // A reserved sibling may already have a worktree but no Harness row yet.
    if (jdbc.sql(
            "select exists(select 1 from space_creation where session_id=? and state='PREPARING')")
        .param(sessionId)
        .query(Boolean.class)
        .single()) {
      throw ChatSpaceThreadOperations.conflict();
    }
    return new Target(sessionId, placement);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  Scope preview(Long actor, Long spaceId, Long threadId) {
    Long sessionId = lockTarget(actor, spaceId, threadId).sessionId();
    String session = threads.lockSessionTitle(sessionId);
    var branches = threads.threads(List.of(sessionId));
    var branch =
        branches.stream()
            .filter(t -> threadId.equals(t.id()))
            .findFirst()
            .orElseThrow(() -> DomainException.notFound("thread"));
    return new Scope(session + "/" + branch.title(), branches.size() == 1);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  void delete(
      Long actor, Long spaceId, Long threadId, Runnable authorize, Consumer<Scope> confirm) {
    var target = lockTarget(actor, spaceId, threadId);
    Long sessionId = target.sessionId();
    var placement = target.placement();
    // Execution lookup opens a Harness snapshot and cannot nest inside deleteBranch.
    authorize.run();
    deletion.deleteBranch(
        sessionId,
        threadId,
        scope -> {
          boolean lastBranch = scope.lastBranch();
          confirm.accept(new Scope(scope.sessionName() + "/" + scope.branchName(), lastBranch));
          operations.requireFree(threadId);
          targets.beforeThreadDelete(threadId);
          if (placement.cwd() == null) {
            cleanup.enqueue(placement.environmentId(), sessionId, threadId, lastBranch);
          }
          creations.markDeleted(threadId);
          if (lastBranch) {
            jdbc.sql(
                    """
            with removed as (
              delete from space_session where session_id = ? and space_id = ?
              returning folder_id, position
            )
            update space_session s set position = s.position - 1, updated_at = current_timestamp
            from removed r where s.space_id = ? and s.folder_id is not distinct from r.folder_id
              and s.position > r.position
            """)
                .params(sessionId, spaceId, spaceId)
                .update();
          }
        });
    spaces.directoryChanged(spaceId);
  }
}
