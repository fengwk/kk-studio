package fun.fengwk.kkstudio.platform.harness.access;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.api.ActiveExecution;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.daemon.server.ExecutionOwnership;

import java.util.List;
import java.util.Optional;

/** Joins the frozen Harness identity with current space authorization in one read snapshot. */
@Component
public class HarnessExecutionLookup implements ExecutionLookup, ExecutionOwnership {
  // HarnessRuntime 通过 Shell 作业处理器依赖执行查询。
  private final ObjectProvider<HarnessRuntime> runtimes;
  private final SpaceAccess access;
  private final HarnessPlacementQuery placements;
  private final ThreadWorkspaces workspaces;

  public HarnessExecutionLookup(
      ObjectProvider<HarnessRuntime> runtimes,
      SpaceAccess access,
      HarnessPlacementQuery placements,
      ThreadWorkspaces workspaces) {
    this.runtimes = runtimes;
    this.access = access;
    this.placements = placements;
    this.workspaces = workspaces;
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Optional<Execution> find(Long executionId) {
    return runtimes.getObject().findActiveExecution(executionId).flatMap(this::authorize);
  }

  /** The caller holds the source tree lock in a read-committed admission transaction. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public Optional<Execution> findInAdmission(Long executionId) {
    return runtimes
        .getObject()
        .findActiveExecutionInAdmission(executionId)
        .flatMap(this::authorize);
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public boolean ownsEnvironment(Long executionId, Long controlId, Long environmentId) {
    // authorize rechecks membership and the frozen environment owner against current grants.
    return runtimes
        .getObject()
        .findActiveExecution(executionId)
        .filter(active -> active.turn().controlId().equals(controlId))
        .filter(active -> active.environmentId().value().equals(environmentId))
        .filter(active -> authorize(active).isPresent())
        .filter(
            active ->
                active.turn().actorId().equals(active.turn().placement().environmentOwnerId()))
        .isPresent();
  }

  public Optional<Execution> authorize(ActiveExecution active) {
    var turn = active.turn();
    var actor = turn.actorId();
    var directory = workspaces.find(active.rootThreadId()).orElse(null);
    var root =
        placements.threadRoots(List.of(active.rootThreadId())).stream()
            .filter(
                candidate ->
                    candidate.threadId().equals(active.rootThreadId())
                        && candidate.rootId().equals(active.rootThreadId())
                        && candidate.kind() == ThreadKind.USER)
            .findFirst()
            .orElse(null);
    if (directory == null || root == null) {
      return Optional.empty();
    }
    Long rootSession = directory.sessionId();
    var current = access.visiblePlacement(actor, rootSession).orElse(null);
    var frozen = turn.placement();
    Long environment = active.environmentId().value();
    if (current == null
        || frozen == null
        || (turn.delegationPath().isEmpty() && !active.sessionId().equals(rootSession))
        || !rootSession.equals(root.sessionId())
        || !turn.spaceId().equals(current.spaceId())
        || !environment.equals(current.environmentId())
        || !environment.equals(frozen.environmentId())
        || !environment.equals(directory.environmentId())
        || !frozen.cwd().equals(directory.cwd())
        || access.revoked(turn)) {
      return Optional.empty();
    }
    return Optional.of(
        new Execution(
            turn.controlId(),
            actor,
            active.sessionId(),
            rootSession,
            active.rootThreadId(),
            current.spaceId(),
            environment,
            directory.cwd(),
            turn.agent().agentId()));
  }
}
