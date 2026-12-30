package fun.fengwk.kkstudio.studio;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization.Grant;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Asset;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTarget;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTargetType;

import java.util.List;

/** Locks schedule targets and resolves their agent authorization for editing and execution. */
@Component
class ChatSpaceScheduleTargets {
  private final HarnessTurnAuthorization authorization;
  private final ChatSpaceSessionCreation sessions;
  private final HarnessPlacementQuery placements;
  private final SpaceRelations relations;
  private final SpaceAccess access;
  private final AgentRuntimeReader agentRuntimes;
  private final HarnessRuntime harness;
  private final AgentAccessQuery agents;
  private final EnvironmentAccessQuery environments;

  ChatSpaceScheduleTargets(
      HarnessTurnAuthorization authorization,
      ChatSpaceSessionCreation sessions,
      HarnessPlacementQuery placements,
      SpaceRelations relations,
      SpaceAccess access,
      AgentRuntimeReader agentRuntimes,
      HarnessRuntime harness,
      AgentAccessQuery agents,
      EnvironmentAccessQuery environments) {
    this.agents = agents;
    this.environments = environments;
    this.authorization = authorization;
    this.sessions = sessions;
    this.placements = placements;
    this.relations = relations;
    this.access = access;
    this.agentRuntimes = agentRuntimes;
    this.harness = harness;
  }

  /** After a failed attempt, only loss of membership or personal assets warrants suspension. */
  boolean stillAuthorized(Long actor, Long spaceId, Long agentId, @Nullable Long environmentId) {
    return environmentId != null
        && relations.lockMembership(spaceId, actor, false)
        && actor.equals(agents.activeOwners(List.of(agentId)).get(agentId))
        && actor.equals(environments.activeOwners(List.of(environmentId)).get(environmentId));
  }

  private static void requireOwned(Long actor, Long agentOwner, Long environmentOwner) {
    if (!actor.equals(agentOwner) || !actor.equals(environmentOwner)) {
      throw DomainException.forbidden(
          "SCHEDULE_OWN_ASSETS_REQUIRED", "Schedules require personal assets");
    }
  }

  AgentRuntime resolveAgent(Long agentId, Grant grant) {
    return resolveAgent(agentId, grant.agentOwnerId());
  }

  AgentRuntime resolveAgent(Long agentId, Long agentOwnerId) {
    AgentRuntime agent = agentRuntimes.resolve(agentId, null);
    if (!agent.ownerId().equals(agentOwnerId)) {
      throw DomainException.conflict("ASSET_OWNER_CHANGED", "Agent authorization changed");
    }
    return agent;
  }

  Grant lockTarget(
      Long actor,
      Long spaceId,
      @Nullable Long sessionId,
      Long agentId,
      ScheduleTarget target,
      boolean exclusiveBranchSpace) {
    return lockTarget(
        actor, spaceId, sessionId, agentId, target, exclusiveBranchSpace, target.cwd());
  }

  Grant lockTarget(
      Long actor,
      Long spaceId,
      @Nullable Long sessionId,
      Long agentId,
      ScheduleTarget target,
      boolean exclusiveBranchSpace,
      @Nullable String resolvedCwd) {
    if (target.type() == ScheduleTargetType.NEW_SESSION) {
      var grant =
          authorization.lockNewSession(
              actor, spaceId, target.environmentId(), resolvedCwd, agentId);
      requireOwned(actor, grant.agentOwnerId(), grant.placement().environmentOwnerId());
      sessions.requireGroup(spaceId, target.groupId());
      return grant;
    }
    Long threadId = target.threadId();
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
    requireOwned(actor, grant.agentOwnerId(), grant.placement().environmentOwnerId());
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

  /** Locks a MANAGED NEW_SESSION template's assets before host preparation produces its cwd. */
  List<SpaceAccess.Qualification> lockManagedTemplate(
      Long actor, Long spaceId, Long environmentId, @Nullable Long groupId, Long agentId) {
    var grants =
        access.lockUse(
            actor,
            spaceId,
            List.of(
                new Asset(AssetKind.ENVIRONMENT, environmentId),
                new Asset(AssetKind.AGENT, agentId)),
            true);
    requireOwned(
        actor,
        ownerOf(grants, AssetKind.AGENT, agentId),
        ownerOf(grants, AssetKind.ENVIRONMENT, environmentId));
    sessions.requireGroup(spaceId, groupId);
    return grants;
  }

  static Long ownerOf(List<SpaceAccess.Qualification> grants, AssetKind kind, Long id) {
    return grants.stream()
        .filter(grant -> grant.asset().kind() == kind && grant.asset().id().equals(id))
        .map(SpaceAccess.Qualification::ownerId)
        .findFirst()
        .orElseThrow(ChatSpaceScheduleRules::notFound);
  }

  record TargetPlacement(Long spaceId, @Nullable Long sessionId) {}

  TargetPlacement requireTarget(
      Long actor, @Nullable Long spaceId, Long agentId, ScheduleTarget target) {
    if (agentId == null
        || agentId <= 0
        || target == null
        || target.type() == null
        || (target.threadId() != null && target.threadId() <= 0)
        || (target.environmentId() != null && target.environmentId() <= 0)
        || (target.groupId() != null && target.groupId() <= 0)) {
      throw ChatSpaceScheduleRules.invalid();
    }
    if (target.type() == ScheduleTargetType.NEW_SESSION) {
      String cwd = target.cwd();
      WorkspaceMode mode = target.workspaceMode();
      if (spaceId == null
          || spaceId <= 0
          || target.threadId() != null
          || target.environmentId() == null
          || mode == null) {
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
    } else if (spaceId != null
        || target.threadId() == null
        || target.workspaceMode() != null
        || target.environmentId() != null
        || target.cwd() != null
        || target.groupId() != null) {
      throw ChatSpaceScheduleRules.invalid();
    }
    var source = source(target);
    if (target.type() == ScheduleTargetType.NEW_SESSION
        && target.workspaceMode() == WorkspaceMode.MANAGED) {
      var grants =
          lockManagedTemplate(actor, spaceId, target.environmentId(), target.groupId(), agentId);
      AgentRuntime agent = agentRuntimes.resolve(agentId, null);
      if (!agent.ownerId().equals(ownerOf(grants, AssetKind.AGENT, agentId))) {
        throw DomainException.conflict("ASSET_OWNER_CHANGED", "Agent authorization changed");
      }
      if (agent.agent().config() instanceof AgentConfig.Local local
          && !target.environmentId().equals(local.environmentId())) {
        throw DomainException.conflict(
            "LOCAL_ENVIRONMENT_MISMATCH", "Local Agent is bound to another Environment");
      }
      return new TargetPlacement(spaceId, null);
    }
    Long session = source == null ? null : source.sessionId();
    if (session != null) {
      spaceId =
          relations.placement(session).orElseThrow(ChatSpaceScheduleRules::notFound).spaceId();
    }
    var grant = lockTarget(actor, spaceId, session, agentId, target, false);
    var agent = resolveAgent(agentId, grant);
    TurnPreparation.requireBoundEnvironment(agent, grant.placement());
    return new TargetPlacement(spaceId, session);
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

  private static void requireContinueRoot(ThreadState state, Long threadId) {
    if (!state.id().equals(threadId)
        || !state.rootThreadId().equals(threadId)
        || state.parentThreadId() != null
        || state.kind() != ThreadKind.USER) {
      throw DomainException.conflict(
          "SCHEDULE_TARGET_CHANGED", "Schedule target must be a user execution root");
    }
  }
}
