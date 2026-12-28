package fun.fengwk.kkstudio.platform.harness.access;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.api.ActiveExecution;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Joins the frozen Harness identity with current space authorization in one read snapshot. */
@Component
public class HarnessExecutionLookup implements ExecutionLookup {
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
  public Optional<Execution> find(UUID executionId) {
    return runtimes.getObject().findActiveExecution(executionId).flatMap(this::authorize);
  }

  public Optional<Execution> authorize(ActiveExecution active) {
    var turn = active.turn();
    var actor = turn.actorId();
    boolean delegated = !turn.delegationPath().isEmpty();
    UUID authorizationSession = active.sessionId();
    if (delegated) {
      var roots = placements.threadRoots(List.of(active.rootThreadId()));
      if (roots.isEmpty()) {
        return Optional.empty();
      }
      authorizationSession = roots.getFirst().sessionId();
    }
    var current = access.visiblePlacement(actor, authorizationSession).orElse(null);
    var directory = workspaces.find(active.rootThreadId()).orElse(null);
    var frozen = turn.placement();
    UUID environment = active.environmentId().value();
    if (current == null
        || directory == null
        || frozen == null
        || !turn.spaceId().equals(current.spaceId())
        || !environment.equals(current.environmentId())
        || !environment.equals(frozen.environmentId())
        || !environment.equals(directory.environmentId())
        || !directory.sessionId().equals(authorizationSession)
        || !frozen.cwd().equals(directory.cwd())
        || access.revoked(turn)) {
      return Optional.empty();
    }
    return Optional.of(
        new Execution(
            turn.controlId(),
            actor,
            active.sessionId(),
            active.rootThreadId(),
            current.spaceId(),
            environment,
            directory.cwd()));
  }
}
