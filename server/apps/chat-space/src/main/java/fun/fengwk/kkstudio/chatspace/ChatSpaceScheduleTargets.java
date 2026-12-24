package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleTargetDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleTargetDTO.Type;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization.Grant;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations.ItemKind;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Locks schedule targets and resolves their agent authorization for editing and execution. */
@Component
class ChatSpaceScheduleTargets {
  private final HarnessTurnAuthorization authorization;
  private final ChatSpaceSessionCreation sessions;
  private final HarnessPlacementQuery placements;
  private final SpaceRelations relations;
  private final ObjectProvider<AgentRuntimeReader> agentRuntimes;
  private final ObjectProvider<HarnessRuntime> harness;

  ChatSpaceScheduleTargets(
      HarnessTurnAuthorization authorization,
      ChatSpaceSessionCreation sessions,
      HarnessPlacementQuery placements,
      SpaceRelations relations,
      ObjectProvider<AgentRuntimeReader> agentRuntimes,
      ObjectProvider<HarnessRuntime> harness) {
    this.authorization = authorization;
    this.sessions = sessions;
    this.placements = placements;
    this.relations = relations;
    this.agentRuntimes = agentRuntimes;
    this.harness = harness;
  }

  AgentRuntime resolveAgent(UUID agentId, Grant grant) {
    AgentRuntime agent = agentRuntimes.getObject().resolve(agentId, null);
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
      ChatSpaceScheduleTargetDTO target,
      boolean exclusiveBranchSpace) {
    if (target.type() == Type.NEW_SESSION) {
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
        exclusiveBranchSpace && target.type() == Type.BRANCH
            ? authorization.lockBranchStart(actor, threadId, agentId, spaceId)
            : authorization.lockStart(actor, threadId, agentId, spaceId);
    var locked =
        relations
            .lockPlacement(spaceId, ItemKind.SESSION, sessionId)
            .orElseThrow(ChatSpaceScheduleRules::notFound);
    if (!spaceId.equals(locked.spaceId())
        || !Objects.equals(
            locked.environmentId(),
            grant.placement() == null ? null : grant.placement().environmentId())
        || !Objects.equals(
            locked.cwd(), grant.placement() == null ? null : grant.placement().cwd())) {
      throw DomainException.conflict("TURN_PLACEMENT_CHANGED", "Schedule placement changed");
    }
    return grant;
  }

  @Nullable UUID requireTarget(
      UUID actor, UUID spaceId, UUID agentId, ChatSpaceScheduleTargetDTO target) {
    if (agentId == null || target == null || target.type() == null) {
      throw ChatSpaceScheduleRules.invalid();
    }
    if (target.type() == Type.NEW_SESSION) {
      String cwd = target.cwd();
      if (target.threadId() != null
          || target.environmentId() == null
          || cwd == null
          || (!DaemonWorkdirSyntax.isAbsolutePath(cwd, DaemonOperatingSystem.LINUX)
              && !DaemonWorkdirSyntax.isAbsolutePath(cwd, DaemonOperatingSystem.WINDOWS))) {
        throw ChatSpaceScheduleRules.invalid();
      }
    } else if (target.threadId() == null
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

  @Nullable ThreadState source(ChatSpaceScheduleTargetDTO target) {
    if (target.type() == Type.NEW_SESSION) {
      return null;
    }
    var state =
        harness
            .getObject()
            .findThreadState(target.threadId())
            .orElseThrow(ChatSpaceScheduleRules::notFound);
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
