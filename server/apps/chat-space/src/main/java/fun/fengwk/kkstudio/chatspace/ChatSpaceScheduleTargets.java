package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTarget;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTargetType;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization.Grant;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;

import java.util.List;
import java.util.UUID;

/** Locks schedule targets and resolves their agent authorization for editing and execution. */
@Component
class ChatSpaceScheduleTargets {
  private final HarnessTurnAuthorization authorization;
  private final ChatSpaceSessionCreation sessions;
  private final HarnessPlacementQuery placements;
  private final SpaceRelations relations;
  private final AgentRuntimeReader agentRuntimes;
  private final HarnessRuntime harness;

  ChatSpaceScheduleTargets(
      HarnessTurnAuthorization authorization,
      ChatSpaceSessionCreation sessions,
      HarnessPlacementQuery placements,
      SpaceRelations relations,
      AgentRuntimeReader agentRuntimes,
      HarnessRuntime harness) {
    this.authorization = authorization;
    this.sessions = sessions;
    this.placements = placements;
    this.relations = relations;
    this.agentRuntimes = agentRuntimes;
    this.harness = harness;
  }

  AgentRuntime resolveAgent(UUID agentId, Grant grant) {
    AgentRuntime agent = agentRuntimes.resolve(agentId, null);
    if (!agent.ownerId().equals(grant.agentOwnerId())) {
      throw DomainException.conflict("ASSET_OWNER_CHANGED", "Agent authorization changed");
    }
    return agent;
  }

  Grant lockTarget(
      UUID actor,
      UUID spaceId,
      @Nullable UUID sessionId,
      UUID agentId,
      ScheduleTarget target,
      boolean exclusiveBranchSpace) {
    if (target.type() == ScheduleTargetType.NEW_SESSION) {
      var grant =
          authorization.lockNewSession(
              actor, spaceId, target.environmentId(), target.cwd(), agentId);
      sessions.requireGroup(spaceId, target.groupId());
      return grant;
    }
    UUID threadId = target.threadId();
    List<HarnessPlacementQuery.ThreadRoot> roots = placements.threadRoots(List.of(threadId));
    HarnessPlacementQuery.ThreadRoot root =
        roots.stream()
            .filter(value -> value.threadId().equals(threadId) && value.rootId().equals(threadId))
            .findFirst()
            .orElseThrow(ChatSpaceScheduleRules::notFound);
    if (!sessionId.equals(root.sessionId()) || root.kind() != ThreadKind.USER) {
      throw DomainException.conflict("SCHEDULE_TARGET_CHANGED", "Schedule Thread changed");
    }
    Grant grant =
        exclusiveBranchSpace && target.type() == ScheduleTargetType.BRANCH
            ? authorization.lockBranchStart(actor, threadId, agentId, spaceId)
            : authorization.lockStart(actor, threadId, agentId, spaceId);
    var locked =
        relations.lockPlacement(spaceId, sessionId).orElseThrow(ChatSpaceScheduleRules::notFound);
    var placement = grant.placement();
    if (!spaceId.equals(locked.spaceId())
        || !placement.environmentId().equals(locked.environmentId())
        || (locked.cwd() != null && !placement.cwd().equals(locked.cwd()))) {
      throw DomainException.conflict("TURN_PLACEMENT_CHANGED", "Schedule placement changed");
    }
    return grant;
  }

  @Nullable UUID requireTarget(UUID actor, UUID spaceId, UUID agentId, ScheduleTarget target) {
    if (agentId == null || target == null || target.type() == null) {
      throw ChatSpaceScheduleRules.invalid();
    }
    if (target.type() == ScheduleTargetType.NEW_SESSION) {
      String cwd = target.cwd();
      WorkspaceMode mode = target.workspaceMode();
      if (target.threadId() != null || target.environmentId() == null || mode == null) {
        throw ChatSpaceScheduleRules.invalid();
      }
      if (mode == WorkspaceMode.MANAGED) {
        if (cwd != null) {
          throw ChatSpaceScheduleRules.invalid();
        }
      } else if (cwd == null
          || (!DaemonWorkdirSyntax.isAbsolutePath(cwd, DaemonOperatingSystem.LINUX)
              && !DaemonWorkdirSyntax.isAbsolutePath(cwd, DaemonOperatingSystem.WINDOWS))) {
        throw ChatSpaceScheduleRules.invalid();
      }
    } else if (target.threadId() == null
        || target.workspaceMode() != null
        || target.environmentId() != null
        || target.cwd() != null
        || target.groupId() != null) {
      throw ChatSpaceScheduleRules.invalid();
    }
    var source = source(target);
    UUID session = source == null ? null : source.sessionId();
    var grant = lockTarget(actor, spaceId, session, agentId, target, false);
    var agent = resolveAgent(agentId, grant);
    TurnPreparation.requireBoundEnvironment(agent, grant.placement());
    return session;
  }

  @Nullable ThreadState source(ScheduleTarget target) {
    if (target.type() == ScheduleTargetType.NEW_SESSION) {
      return null;
    }
    var state =
        harness.findThreadState(target.threadId()).orElseThrow(ChatSpaceScheduleRules::notFound);
    requireContinueRoot(state, target.threadId());
    return state;
  }

  private static void requireContinueRoot(ThreadState state, UUID threadId) {
    if (!state.id().equals(threadId)
        || !state.rootThreadId().equals(threadId)
        || state.parentThreadId() != null
        || state.kind() != ThreadKind.USER) {
      throw DomainException.conflict(
          "SCHEDULE_TARGET_CHANGED", "Schedule target must be a user execution root");
    }
  }
}
