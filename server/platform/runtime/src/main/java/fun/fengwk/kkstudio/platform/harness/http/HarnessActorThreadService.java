package fun.fengwk.kkstudio.platform.harness.http;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.session.Names;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessActorThreadDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessLastExecutionDTO;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/** Read-only, actor-scoped recent execution roots for the workspace Status view. */
@Service
public class HarnessActorThreadService {
  private static final int LIMIT = 50;

  private final HarnessRuntime runtime;
  private final HarnessPlacementQuery placements;
  private final HarnessVisibility visibility;
  private final SpaceRelations spaces;

  public HarnessActorThreadService(
      HarnessRuntime runtime,
      HarnessPlacementQuery placements,
      HarnessVisibility visibility,
      SpaceRelations spaces) {
    this.runtime = Objects.requireNonNull(runtime, "runtime");
    this.placements = Objects.requireNonNull(placements, "placements");
    this.visibility = Objects.requireNonNull(visibility, "visibility");
    this.spaces = Objects.requireNonNull(spaces, "spaces");
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<HarnessActorThreadDTO> list(StudioPrincipal actor) {
    var recent = placements.recentActorThreads(actor.userId(), LIMIT);
    var visible = visibility.visibleThreads(actor, recent);
    var statuses = runtime.getThreadStatuses(recent.stream().filter(visible::containsKey).toList());
    var outcomes =
        placements.latestOwnedExecutions(
            actor.userId(),
            statuses.stream()
                .filter(status -> status.runtimeStatus() == ThreadRuntimeStatus.IDLE)
                .map(status -> status.thread().id())
                .toList());
    Map<UUID, String> titles = new HashMap<>();
    var sessions =
        placements
            .sessions(
                statuses.stream().map(status -> status.thread().sessionId()).distinct().toList())
            .stream()
            .collect(
                Collectors.toMap(
                    HarnessPlacementQuery.SessionTitle::id,
                    HarnessPlacementQuery.SessionTitle::title));
    List<HarnessActorThreadDTO> result = new ArrayList<>(statuses.size());
    for (var status : statuses) {
      var thread = status.thread();
      var active = status.activeTurn();
      HarnessActorThreadDTO dto = new HarnessActorThreadDTO();
      dto.setThreadId(thread.id().toString());
      dto.setSessionId(thread.sessionId().toString());
      String session = sessions.get(thread.sessionId());
      dto.setName(
          thread.name().equals(Names.rootThreadName()) ? session : session + " · " + thread.name());
      dto.setHeadEntryId(thread.headEntryId().toString());
      dto.setVersion(thread.version());
      dto.setUpdatedAt(thread.updatedAt());
      dto.setCurrentActorId(active == null ? null : active.actorId().toString());
      UUID spaceId = visible.get(thread.id()).placement().spaceId();
      dto.setSpaceId(spaceId.toString());
      dto.setSpaceName(titles.computeIfAbsent(spaceId, id -> spaces.title(id).orElseThrow()));
      var last = outcomes.get(thread.id());
      if (status.runtimeStatus() == ThreadRuntimeStatus.IDLE && last != null) {
        dto.setLastExecution(
            new HarnessLastExecutionDTO(
                last.turnId().toString(),
                last.endEntryId().toString(),
                last.outcome(),
                last.endedAt()));
      }
      dto.setStatus(
          status.runtimeStatus() != ThreadRuntimeStatus.IDLE
              ? "RUNNING"
              : last != null && last.outcome() == TurnEndOutcome.FAILED ? "FAILED" : "COMPLETED");
      result.add(dto);
    }
    return List.copyOf(result);
  }
}
