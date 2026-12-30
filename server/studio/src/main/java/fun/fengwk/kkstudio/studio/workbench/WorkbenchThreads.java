package fun.fengwk.kkstudio.studio.workbench;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;

import java.util.List;

@Service
public class WorkbenchThreads {
  public record Location(String spaceId, String sessionId) {}

  private final HarnessPlacementQuery harness;
  private final SpaceAccess access;

  public WorkbenchThreads(HarnessPlacementQuery harness, SpaceAccess access) {
    this.harness = harness;
    this.access = access;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Location resolve(Long actor, Long threadId) {
    var root =
        harness.threadRoots(List.of(threadId)).stream()
            .filter(thread -> thread.kind() == ThreadKind.USER && threadId.equals(thread.rootId()))
            .findFirst()
            .orElseThrow(() -> DomainException.notFound("thread"));
    return access
        .visiblePlacement(actor, root.sessionId())
        .map(placement -> new Location(placement.spaceId().toString(), root.sessionId().toString()))
        .orElseThrow(() -> DomainException.notFound("thread"));
  }
}
