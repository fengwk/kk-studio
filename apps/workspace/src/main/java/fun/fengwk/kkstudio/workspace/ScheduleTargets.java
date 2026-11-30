package fun.fengwk.kkstudio.workspace;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO.TextDTO;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership.Kind;
import fun.fengwk.kkstudio.workspace.dto.ScheduleDTO;
import fun.fengwk.kkstudio.workspace.dto.ScheduleTargetDTO;
import fun.fengwk.kkstudio.workspace.dto.SessionCreateDTO;
import fun.fengwk.kkstudio.workspace.dto.TurnCutDTO;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
class ScheduleTargets {
  private final WorkspacePlacements placements;
  private final HarnessPlacementQuery harness;
  private final ObjectProvider<HarnessRuntime> runtimes;
  private final AgentRepository agents;
  private final WorkspaceSessions sessions;

  ScheduleTargets(
      WorkspacePlacements placements,
      HarnessPlacementQuery harness,
      ObjectProvider<HarnessRuntime> runtimes,
      AgentRepository agents,
      WorkspaceSessions sessions) {
    this.placements = placements;
    this.harness = harness;
    this.runtimes = runtimes;
    this.agents = agents;
    this.sessions = sessions;
  }

  void validate(UUID space, ScheduleTargetDTO target) {
    UUID source = requireTarget(space, target);
    if (target.turnEndEntryId() != null) {
      try {
        runtimes.getObject().validateBranchCut(source, target.turnEndEntryId());
      } catch (DomainException ex) {
        if ("INVALID_TURN_END".equals(ex.reason())) {
          throw DomainException.validationReason("INVALID_TURN_END", "Invalid branch cut");
        }
        throw ex;
      }
    }
  }

  // The caller holds membership for this workspace; placement fences the target to that scope.
  private UUID requireTarget(UUID space, ScheduleTargetDTO t) {
    if (t == null || t.type() == null) {
      throw WorkspaceSchedules.invalid();
    }
    if (t.type() == ScheduleTargetDTO.Type.NEW_SESSION) {
      if (t.folderId() == null
          || t.agentName() == null
          || t.agentName().isBlank()
          || t.sessionId() != null
          || t.sourceThreadId() != null
          || t.turnEndEntryId() != null
          || t.threadId() != null) {
        throw WorkspaceSchedules.invalid();
      }
      placements.requireFolder(space, t.folderId());
      agents.getByName(t.agentName());
      return null;
    }
    boolean branch = t.type() == ScheduleTargetDTO.Type.BRANCH;
    if (t.folderId() != null
        || t.agentName() != null
        || t.sessionId() == null
        || (t.sourceThreadId() != null) != branch
        || (t.turnEndEntryId() != null) != branch
        || (t.threadId() != null) == branch) {
      throw WorkspaceSchedules.invalid();
    }
    placements.require(space, t.sessionId(), Kind.SESSION);
    UUID id = branch ? t.sourceThreadId() : t.threadId();
    harness
        .thread(id)
        .filter(thread -> thread.sessionId().equals(t.sessionId()))
        .orElseThrow(WorkspaceService::resourceNotFound);
    return id;
  }

  /** Null means the relevant execution tree still has obligations or has been stopped. */
  UUID submit(StudioPrincipal actor, UUID space, ScheduleDTO schedule, UUID key, UUID previous) {
    var t = schedule.target();
    UUID source = requireTarget(space, t);
    var runtime = runtimes.getObject();
    var roots = new ArrayList<UUID>();
    if (source != null) {
      roots.add(source);
    }
    switch (t.type()) {
      case NEW_SESSION -> roots.add(WorkspaceSessions.mainId(actor, space, key));
      case BRANCH -> roots.add(WorkspaceService.derivedId("branch", t.sessionId(), key));
      case CONTINUE -> previous = source;
    }
    if (previous != null) {
      roots.add(previous);
    }
    runtime.lockExecutionTrees(roots);
    if (previous != null
        && (harness.hasPendingInputOrTurn(previous)
            || !runtime.executionSettled(previous, t.type() == ScheduleTargetDTO.Type.CONTINUE))) {
      return null;
    }
    var message = List.of(new TextDTO(schedule.message()));
    if (t.type() == ScheduleTargetDTO.Type.NEW_SESSION) {
      return sessions
          .create(
              actor,
              space,
              key,
              new SessionCreateDTO(
                  t.folderId(), t.agentName(), List.copyOf(message), null, null, null))
          .threadId();
    }
    UUID thread = source;
    if (t.type() == ScheduleTargetDTO.Type.BRANCH) {
      thread =
          sessions
              .branch(
                  actor,
                  space,
                  t.sessionId(),
                  key,
                  new TurnCutDTO(source, t.turnEndEntryId(), "Scheduled " + key))
              .threadId();
    }
    sessions.submitScheduledMessage(actor.userId(), thread, schedule.message(), key);
    return thread;
  }
}
