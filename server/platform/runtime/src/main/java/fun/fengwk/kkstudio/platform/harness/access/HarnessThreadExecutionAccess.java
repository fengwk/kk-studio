package fun.fengwk.kkstudio.platform.harness.access;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;

import java.util.Optional;

/** Admits an explicit public target under the real command source, not a synthetic login. */
@Component
public class HarnessThreadExecutionAccess {
  private final HarnessExecutionLookup executions;
  private final HarnessVisibility visibility;
  private final ThreadOperationAdmission admission;

  public HarnessThreadExecutionAccess(
      HarnessExecutionLookup executions,
      HarnessVisibility visibility,
      ThreadOperationAdmission admission) {
    this.executions = executions;
    this.visibility = visibility;
    this.admission = admission;
  }

  public Target target(Execution source, Long executionId, Long threadId) {
    return new Target(source, executionId, threadId);
  }

  public final class Target {
    private final Execution source;
    private final Long executionId;
    private final Long threadId;

    private Target(Execution source, Long executionId, Long threadId) {
      this.source = source;
      this.executionId = executionId;
      this.threadId = threadId;
    }

    public Long actor() {
      return source.actor();
    }

    public Long space() {
      return requireCurrent().spaceId();
    }

    public Long threadId() {
      return threadId;
    }

    public boolean owns(TurnIdentity turn) {
      return actor().equals(turn.actorId()) && space().equals(turn.spaceId());
    }

    public Placement requireCurrent() {
      return requireCurrent(executions.find(executionId));
    }

    /** In the write transaction, after target product locks and before the kernel mutation. */
    public void lockAndRecheck() {
      admission.lockExecutionTrees(source.rootThread(), threadId);
      requireCurrent(executions.findInAdmission(executionId));
    }

    private Placement requireCurrent(Optional<Execution> current) {
      if (current.filter(source::equals).isEmpty()) {
        throw HarnessVisibility.notFound();
      }
      return visibility.requirePublicPlacement(actor(), threadId);
    }
  }
}
