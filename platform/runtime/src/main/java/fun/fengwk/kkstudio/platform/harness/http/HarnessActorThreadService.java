package fun.fengwk.kkstudio.platform.harness.http;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessActorThreadDTO;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.orchestration.HarnessVisibility;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Read-only, actor-scoped recent execution roots for the workspace Status view. */
@Service
public class HarnessActorThreadService {
  private static final int LIMIT = 50;

  private final HarnessRuntime runtime;
  private final HarnessPlacementQuery placements;
  private final HarnessVisibility visibility;

  public HarnessActorThreadService(
      HarnessRuntime runtime, HarnessPlacementQuery placements, HarnessVisibility visibility) {
    this.runtime = Objects.requireNonNull(runtime, "runtime");
    this.placements = Objects.requireNonNull(placements, "placements");
    this.visibility = Objects.requireNonNull(visibility, "visibility");
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<HarnessActorThreadDTO> list(StudioPrincipal actor) {
    var recent = placements.recentActorThreads(actor.userId(), LIMIT);
    var visible =
        visibility.visibleThreads(
            actor, recent.stream().map(HarnessPlacementQuery.ActorThread::id).toList());
    List<HarnessActorThreadDTO> result = new ArrayList<>();
    for (var item : recent) {
      if (!visible.containsKey(item.id())) {
        continue;
      }
      var snapshot = runtime.getThreadSnapshot(item.id());
      HarnessActorThreadDTO dto = new HarnessActorThreadDTO();
      dto.setThreadId(item.id().toString());
      dto.setSessionId(item.sessionId().toString());
      dto.setName(item.title());
      dto.setHeadEntryId(snapshot.thread().headEntryId().toString());
      dto.setVersion(snapshot.thread().version());
      dto.setUpdatedAt(snapshot.thread().updatedAt());
      TurnIdentity active =
          TurnIdentity.active(snapshot.thread(), snapshot.entryState(), snapshot.queuedCommands());
      dto.setCurrentActorId(active == null ? null : active.actorId().toString());
      dto.setStatus(
          status(actor.userId(), snapshot.runtimeStatus(), snapshot.entrySlice().entries()));
      result.add(dto);
    }
    return List.copyOf(result);
  }

  private static String status(
      UUID actorId, ThreadRuntimeStatus runtimeStatus, List<Entry> entries) {
    if (runtimeStatus == ThreadRuntimeStatus.RUNNING
        || runtimeStatus == ThreadRuntimeStatus.WAITING
        || runtimeStatus == ThreadRuntimeStatus.EXIT_PENDING) {
      return "RUNNING";
    }
    Map<UUID, TurnStartPayload> starts = new HashMap<>();
    TurnEndOutcome latest = null;
    for (Entry entry : entries) {
      if (entry.payload() instanceof TurnStartPayload start
          && start.identity() != null
          && actorId.equals(start.identity().actorId())) {
        starts.put(entry.id(), start);
      } else if (entry.payload() instanceof TurnEndPayload end
          && starts.containsKey(end.turnStartEntryId())) {
        latest = end.outcome();
      }
    }
    return latest == TurnEndOutcome.FAILED ? "FAILED" : "COMPLETED";
  }
}
