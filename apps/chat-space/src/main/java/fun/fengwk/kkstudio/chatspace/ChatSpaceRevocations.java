package fun.fengwk.kkstudio.chatspace;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionRunTransactions;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.harness.prompt.PluginPromptTaskService;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceDirectoryInputs;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.ProductAccessRevocation;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;
import fun.fengwk.kkstudio.work.DurableWorkStore;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Coordinates access revocation under the §5.4 lock order. Changes to qualification, execution and
 * schedules share one transaction. Notifications are after-commit hints, not stop requests.
 */
@Component
public class ChatSpaceRevocations implements ProductAccessRevocation {
  private static final String SCHEDULE_WORK_TYPE = "SCHEDULE";
  private static final String ACCESS_TOPIC = "chat_space_access";

  private final JdbcClient jdbc;
  private final StudioUserLock users;
  private final ChatSpaceDirectoryInputs assets;
  private final DurableWorkStore scheduleWork;
  private final HarnessRuntime harness;
  private final CanvasFunctionRunTransactions canvasRuns;
  private final NotificationBus notifications;

  public ChatSpaceRevocations(
      JdbcClient jdbc,
      StudioUserLock users,
      ChatSpaceDirectoryInputs assets,
      PlatformTransactionManager transactions,
      NotificationBus notifications,
      HarnessRuntime harness,
      CanvasFunctionRunTransactions canvasRuns) {
    this.jdbc = jdbc;
    this.users = users;
    this.assets = assets;
    this.notifications = notifications;
    this.harness = harness;
    this.canvasRuns = canvasRuns;
    this.scheduleWork = new DurableWorkStore(SCHEDULE_WORK_TYPE, jdbc, transactions, notifications);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void archiveAsset(UUID ownerId, AssetKind kind, UUID assetId, Runnable archiveWrite) {
    users.acquire(ownerId);
    List<UUID> spaces = discoverArchiveSpaces(ownerId, kind, assetId);
    lockSpaces(spaces);
    requireStableScope(spaces, discoverArchiveSpaces(ownerId, kind, assetId));

    // The callback takes the asset row lock and performs the successful archive write only after
    // owner and all affected-space locks are held.
    archiveWrite.run();
    deleteShare(kind, assetId);

    List<UUID> schedules = lockArchiveSchedules(kind, assetId);
    stopTurns(
        spaces,
        List.of(),
        identity -> usesAsset(identity, kind, assetId, ownerId),
        (identity, fact) ->
            kind == AssetKind.ENVIRONMENT && usesRemoteEnvironment(fact, List.of(assetId)));
    suspend(schedules);
    notifications.publish(ACCESS_TOPIC, "archive:" + assetType(kind) + ":" + assetId);
    publishChanged(spaces);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public <T> T updateAgentDelegations(
      UUID ownerId, UUID parentAgentId, List<UUID> removedSubagentIds, Supplier<T> updateWrite) {
    if (removedSubagentIds.isEmpty()) {
      throw new IllegalArgumentException("removedSubagentIds must not be empty");
    }
    users.acquire(ownerId);
    List<UUID> spaces = discoverDelegationSpaces(ownerId, parentAgentId);
    lockSpaces(spaces);
    requireStableScope(spaces, discoverDelegationSpaces(ownerId, parentAgentId));

    T result = updateWrite.get();
    stopTurns(
        spaces,
        identity ->
            dependsOnDelegation(
                identity.authorizationSource(), ownerId, parentAgentId, removedSubagentIds));
    notifications.publish(ACCESS_TOPIC, "agent-delegation:" + parentAgentId);
    publishChanged(spaces);
    return result;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void disableAccount(UUID userId, Runnable disableWrite) {
    users.acquire(userId);
    List<UUID> environments = assets.ownedEnvironments(userId);
    List<UUID> agents = assets.ownedAgents(userId);
    List<UUID> spaces = discoverAccountSpaces(userId, environments, agents);
    lockSpaces(spaces);
    List<UUID> currentEnvironments = assets.ownedEnvironments(userId);
    List<UUID> currentAgents = assets.ownedAgents(userId);
    requireStableScope(spaces, discoverAccountSpaces(userId, currentEnvironments, currentAgents));
    if (!environments.equals(currentEnvironments) || !agents.equals(currentAgents)) {
      throw scopeConflict();
    }

    List<UUID> schedules = lockAccountSchedules(userId, environments, agents);
    disableWrite.run();
    var stoppedCanvas = stopCanvasRuns(userId, spaces);
    stopTurns(
        spaces,
        stoppedCanvas,
        identity ->
            identity.actorId().equals(userId)
                || identity.agent().ownerId().equals(userId)
                || (identity.placement() != null
                    && currentEnvironments.contains(identity.placement().environmentId())),
        (identity, fact) -> usesRemoteEnvironment(fact, currentEnvironments));
    canvasRuns.deleteRevokedWork(
        stoppedCanvas.stream().map(PluginPromptTaskOrigin::nodeId).toList());
    suspend(schedules);
    notifications.publish(ACCESS_TOPIC, "disabled:" + userId);
    publishChanged(spaces);
  }

  /** Caller holds the exclusive space lock; share IDs must be captured before member cascade. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void removedMember(
      UUID spaceId, UUID memberId, List<UUID> environments, List<UUID> agents) {
    StringBuilder sql =
        new StringBuilder(
            "select s.id from chat_space_schedule s "
                + "where s.chat_space_id=:space and s.enabled and (s.owner_user_id=:member");
    if (!environments.isEmpty()) {
      sql.append(
          " or s.environment_id in (:environments)"
              + " or exists (select 1 from chat_space_item i where i.chat_space_id=s.chat_space_id"
              + " and i.harness_session_id=s.harness_session_id"
              + " and i.environment_id in (:environments))");
    }
    if (!agents.isEmpty()) {
      sql.append(" or s.agent_id in (:agents)");
    }
    sql.append(") order by s.id for update of s");

    var query = jdbc.sql(sql.toString()).param("space", spaceId).param("member", memberId);
    if (!environments.isEmpty()) {
      query = query.param("environments", environments);
    }
    if (!agents.isEmpty()) {
      query = query.param("agents", agents);
    }
    List<UUID> schedules = query.query(UUID.class).list();
    List<UUID> scope = List.of(spaceId);
    var stoppedCanvas = stopCanvasRuns(memberId, scope);
    stopTurns(
        scope,
        stoppedCanvas,
        identity ->
            identity.actorId().equals(memberId)
                || HarnessTurnAuthorization.dependsOnShare(
                    identity, spaceId, AssetKind.AGENT, memberId, agents)
                || HarnessTurnAuthorization.dependsOnShare(
                    identity, spaceId, AssetKind.ENVIRONMENT, memberId, environments),
        (identity, fact) ->
            !identity.actorId().equals(memberId) && usesRemoteEnvironment(fact, environments));
    canvasRuns.deleteRevokedWork(
        stoppedCanvas.stream().map(PluginPromptTaskOrigin::nodeId).toList());
    suspend(schedules);
    notifications.publish(ACCESS_TOPIC, spaceId + ":member:" + memberId);
  }

  /** Caller holds the exclusive space lock and has deleted the selected sharing row. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void unshared(UUID spaceId, boolean environment, UUID assetId, UUID ownerId) {
    String dependency =
        environment
            ? "(s.environment_id=:asset or exists (select 1 from chat_space_item i"
                + " where i.chat_space_id=s.chat_space_id and i.harness_session_id=s.harness_session_id"
                + " and i.environment_id=:asset))"
            : "s.agent_id=:asset";
    List<UUID> schedules =
        jdbc.sql(
                "select s.id from chat_space_schedule s where s.chat_space_id=:space"
                    + " and s.enabled and s.owner_user_id<>:owner and "
                    + dependency
                    + " order by s.id for update of s")
            .param("space", spaceId)
            .param("owner", ownerId)
            .param("asset", assetId)
            .query(UUID.class)
            .list();
    AssetKind kind = environment ? AssetKind.ENVIRONMENT : AssetKind.AGENT;
    stopTurns(
        List.of(spaceId),
        List.of(),
        identity ->
            HarnessTurnAuthorization.dependsOnShare(
                identity, spaceId, kind, ownerId, List.of(assetId)),
        (identity, fact) ->
            environment
                && !identity.actorId().equals(ownerId)
                && usesRemoteEnvironment(fact, List.of(assetId)));
    suspend(schedules);
    notifications.publish(
        ACCESS_TOPIC, spaceId + (environment ? ":environment:" : ":agent:") + assetId);
  }

  private List<PluginPromptTaskOrigin> stopCanvasRuns(UUID actor, List<UUID> spaces) {
    if (spaces.isEmpty()) {
      return List.of();
    }
    var canvasIds =
        jdbc.sql(
                """
        select canvas_id from chat_space_item
        where chat_space_id in (:spaces) and canvas_id is not null
        """)
            .param("spaces", spaces)
            .query(UUID.class)
            .list();
    return canvasRuns.stopRevokedActorRuns(actor, canvasIds);
  }

  private void stopTurns(List<UUID> spaces, Predicate<TurnIdentity> revoked) {
    stopTurns(spaces, List.of(), revoked, (identity, fact) -> false);
  }

  private void stopTurns(
      List<UUID> spaces,
      List<PluginPromptTaskOrigin> promptOrigins,
      Predicate<TurnIdentity> revoked,
      BiPredicate<TurnIdentity, ExecutionExitFact> revokedExecution) {
    if (spaces.isEmpty()) {
      return;
    }
    List<UUID> sessions =
        jdbc.sql(
                """
        select harness_session_id from chat_space_item
        where chat_space_id in (:spaces) and harness_session_id is not null
        """)
            .param("spaces", spaces)
            .query(UUID.class)
            .list();
    // Prompt roots have no ChatSpace placement. Include them before the kernel locks any tree.
    var roots = new ArrayList<>(harness.findExecutionRoots(sessions));
    promptOrigins.stream().map(PluginPromptTaskService::taskId).forEach(roots::add);
    harness.stopRevokedTurns(roots, revoked, revokedExecution);
  }

  private static boolean usesRemoteEnvironment(ExecutionExitFact fact, Collection<UUID> ids) {
    return fact.kind() == ExecutionExitKind.REMOTE && ids.contains(fact.environmentId().value());
  }

  private static boolean usesAsset(
      TurnIdentity identity, AssetKind kind, UUID assetId, UUID ownerId) {
    return switch (kind) {
      case AGENT -> identity.agent().agentId().equals(assetId)
          || delegatesThroughAgent(identity.authorizationSource(), ownerId, assetId);
      case ENVIRONMENT -> identity.placement() != null
          && identity.placement().environmentId().equals(assetId);
    };
  }

  static boolean dependsOnDelegation(
      String authorizationSource,
      UUID ownerId,
      UUID parentAgentId,
      Collection<UUID> removedSubagentIds) {
    for (JsonNode edge : delegations(authorizationSource)) {
      if (ownerId.toString().equals(edge.path("ownerId").asText())
          && parentAgentId.toString().equals(edge.path("parentAgentId").asText())
          && removedSubagentIds.contains(UUID.fromString(edge.path("subagentId").asText()))) {
        return true;
      }
    }
    return false;
  }

  static boolean delegatesThroughAgent(String authorizationSource, UUID ownerId, UUID agentId) {
    for (JsonNode edge : delegations(authorizationSource)) {
      if (ownerId.toString().equals(edge.path("ownerId").asText())
          && (agentId.toString().equals(edge.path("parentAgentId").asText())
              || agentId.toString().equals(edge.path("subagentId").asText()))) {
        return true;
      }
    }
    return false;
  }

  private static JsonNode delegations(String authorizationSource) {
    JsonNode source = HarnessJson.STRICT.readTree(authorizationSource);
    JsonNode edges = source.get("delegations");
    if (edges == null) {
      return HarnessJson.STRICT.createArrayNode();
    }
    if (!edges.isArray()) {
      throw new IllegalStateException("frozen delegation authorization must contain an array");
    }
    return edges;
  }

  private List<UUID> discoverArchiveSpaces(UUID ownerId, AssetKind kind, UUID assetId) {
    String relation = kind == AssetKind.ENVIRONMENT ? "chat_space_environment" : "chat_space_agent";
    String dependency =
        kind == AssetKind.ENVIRONMENT
            ? "s.environment_id=:asset or exists (select 1 from chat_space_item i"
                + " where i.chat_space_id=s.chat_space_id and i.harness_session_id=s.harness_session_id"
                + " and i.environment_id=:asset)"
            : "s.agent_id=:asset";
    return jdbc.sql(
            "select distinct space_id from ("
                + "select chat_space_id as space_id from "
                + relation
                + " where "
                + (kind == AssetKind.ENVIRONMENT ? "environment_id" : "agent_id")
                + "=:asset"
                + " union select chat_space_id from chat_space_member where user_id=:owner"
                + (kind == AssetKind.ENVIRONMENT
                    ? " union select chat_space_id from chat_space_item where environment_id=:asset"
                    : "")
                + " union select s.chat_space_id as space_id from chat_space_schedule s where s.enabled and ("
                + dependency
                + ")) affected order by space_id")
        .param("asset", assetId)
        .param("owner", ownerId)
        .query(UUID.class)
        .list();
  }

  private List<UUID> discoverDelegationSpaces(UUID ownerId, UUID parentAgentId) {
    return jdbc.sql(
            "select distinct space_id from ("
                + "select chat_space_id as space_id from chat_space_member where user_id=:owner"
                + " union select chat_space_id from chat_space_agent where agent_id=:agent"
                + " union select chat_space_id as space_id from chat_space_schedule"
                + " where enabled and agent_id=:agent) affected order by space_id")
        .param("owner", ownerId)
        .param("agent", parentAgentId)
        .query(UUID.class)
        .list();
  }

  private List<UUID> lockArchiveSchedules(AssetKind kind, UUID assetId) {
    String dependency =
        kind == AssetKind.ENVIRONMENT
            ? "s.environment_id=:asset or exists (select 1 from chat_space_item i"
                + " where i.chat_space_id=s.chat_space_id and i.harness_session_id=s.harness_session_id"
                + " and i.environment_id=:asset)"
            : "s.agent_id=:asset";
    return jdbc.sql(
            "select s.id from chat_space_schedule s where s.enabled and ("
                + dependency
                + ") order by s.id for update of s")
        .param("asset", assetId)
        .query(UUID.class)
        .list();
  }

  private List<UUID> discoverAccountSpaces(
      UUID userId, List<UUID> environments, List<UUID> agents) {
    StringBuilder conditions = new StringBuilder("s.enabled and (s.owner_user_id=:user");
    if (!environments.isEmpty()) {
      conditions.append(
          " or s.environment_id in (:environments)"
              + " or exists (select 1 from chat_space_item i where i.chat_space_id=s.chat_space_id"
              + " and i.harness_session_id=s.harness_session_id and i.environment_id in (:environments))");
    }
    if (!agents.isEmpty()) {
      conditions.append(" or s.agent_id in (:agents)");
    }
    conditions.append(")");
    var query =
        jdbc.sql(
                "select distinct space_id from ("
                    + "select chat_space_id as space_id from chat_space_member where user_id=:user"
                    + (environments.isEmpty()
                        ? ""
                        : " union select chat_space_id from chat_space_environment where environment_id in (:environments)"
                            + " union select chat_space_id from chat_space_item where environment_id in (:environments)")
                    + (agents.isEmpty()
                        ? ""
                        : " union select chat_space_id as space_id from chat_space_agent where agent_id in (:agents)")
                    + " union select s.chat_space_id as space_id from chat_space_schedule s where "
                    + conditions
                    + ") affected order by space_id")
            .param("user", userId);
    if (!environments.isEmpty()) {
      query = query.param("environments", environments);
    }
    if (!agents.isEmpty()) {
      query = query.param("agents", agents);
    }
    return query.query(UUID.class).list();
  }

  private List<UUID> lockAccountSchedules(UUID userId, List<UUID> environments, List<UUID> agents) {
    StringBuilder conditions = new StringBuilder("(s.owner_user_id=:user");
    if (!environments.isEmpty()) {
      conditions.append(
          " or s.environment_id in (:environments)"
              + " or exists (select 1 from chat_space_item i where i.chat_space_id=s.chat_space_id"
              + " and i.harness_session_id=s.harness_session_id and i.environment_id in (:environments))");
    }
    if (!agents.isEmpty()) {
      conditions.append(" or s.agent_id in (:agents)");
    }
    conditions.append(")");
    var query =
        jdbc.sql(
                "select s.id from chat_space_schedule s where s.enabled and "
                    + conditions
                    + " order by s.id for update of s")
            .param("user", userId);
    if (!environments.isEmpty()) {
      query = query.param("environments", environments);
    }
    if (!agents.isEmpty()) {
      query = query.param("agents", agents);
    }
    return query.query(UUID.class).list();
  }

  private void lockSpaces(List<UUID> spaceIds) {
    if (!spaceIds.isEmpty()) {
      List<UUID> locked =
          jdbc.sql("select id from chat_space where id in (:ids) order by id for update")
              .param("ids", spaceIds)
              .query(UUID.class)
              .list();
      if (!locked.equals(spaceIds)) {
        throw scopeConflict();
      }
    }
  }

  private static void requireStableScope(List<UUID> locked, List<UUID> current) {
    if (!locked.containsAll(current)) {
      throw scopeConflict();
    }
  }

  private void deleteShare(AssetKind kind, UUID assetId) {
    String table = kind == AssetKind.ENVIRONMENT ? "chat_space_environment" : "chat_space_agent";
    String column = kind == AssetKind.ENVIRONMENT ? "environment_id" : "agent_id";
    jdbc.sql("delete from " + table + " where " + column + "=:asset")
        .param("asset", assetId)
        .update();
  }

  private void publishChanged(List<UUID> spaces) {
    for (UUID spaceId : spaces) {
      notifications.publish(ChatSpaceService.CHANGED_TOPIC, spaceId.toString());
    }
  }

  private static String assetType(AssetKind kind) {
    return kind == AssetKind.ENVIRONMENT ? "environment" : "agent";
  }

  private static RuntimeException scopeConflict() {
    return DomainException.conflict(
        "REVOCATION_SCOPE_CHANGED",
        "Access dependencies changed while revoking; retry the request");
  }

  private void suspend(List<UUID> scheduleIds) {
    for (UUID scheduleId : scheduleIds) {
      jdbc.sql(
              "update chat_space_schedule set enabled=false, version=version+1 where id=:id and enabled")
          .param("id", scheduleId)
          .update();
      scheduleWork.delete(scheduleId);
    }
  }
}
