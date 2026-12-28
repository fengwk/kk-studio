package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceBranchCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreatedDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.Names;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.model.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.harness.AgentRuntimeAdapter;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.http.HarnessRuntimeRequestMapper;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation.Purpose;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation.Target;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Coordinates host preparation, immutable placement and Harness root admission. */
@Service
public class ChatSpaceSessionCreation {
  private final ChatSpaceService spaces;
  private final SessionCwdProbe probe;
  private final SpaceAccess access;
  private final HarnessTurnAuthorization authorization;
  private final AgentRuntimeReader agentRuntimes;
  private final TurnPreparation turnPreparation;
  private final HarnessCommandAcceptanceOrchestrator acceptance;
  private final HarnessRuntime harness;
  private final ModelImageCountLimitResolver limits;
  private final JdbcClient jdbc;
  private final TransactionTemplate writes;

  public ChatSpaceSessionCreation(
      ChatSpaceService spaces,
      SessionCwdProbe probe,
      SpaceAccess access,
      HarnessTurnAuthorization authorization,
      AgentRuntimeReader agentRuntimes,
      TurnPreparation turnPreparation,
      HarnessCommandAcceptanceOrchestrator acceptance,
      HarnessRuntime harness,
      ModelImageCountLimitResolver limits,
      JdbcClient jdbc,
      PlatformTransactionManager transactions) {
    this.spaces = spaces;
    this.probe = probe;
    this.access = access;
    this.authorization = authorization;
    this.agentRuntimes = agentRuntimes;
    this.turnPreparation = turnPreparation;
    this.acceptance = acceptance;
    this.harness = harness;
    this.limits = limits;
    this.jdbc = jdbc;
    writes = new TransactionTemplate(transactions);
    writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public ChatSpaceSessionCreatedDTO create(
      UUID actor, UUID space, UUID key, ChatSpaceSessionCreateDTO request) {
    return create(actor, space, key, request, null, null);
  }

  public ChatSpaceSessionCreatedDTO create(
      UUID actor,
      UUID space,
      UUID key,
      ChatSpaceSessionCreateDTO request,
      @Nullable Runnable beforeAccept,
      @Nullable Runnable afterAccept) {
    String title = normalizeTitle(request.title());
    var environment = request.environmentId();
    var agentId = request.agentId();
    String cwd = request.cwd();
    if (environment == null || agentId == null || cwd == null || cwd.isBlank()) {
      throw DomainException.validation("session", "Environment, cwd and Agent are required");
    }
    AgentMessage message =
        request.contents() == null
            ? null
            : new AgentMessage(
                AgentMessageRole.USER,
                HarnessRuntimeRequestMapper.toUserMessageContents(request.contents()));
    String scope = actor.toString() + space + key;
    UUID sessionId = id("session", scope);
    UUID threadId = id("thread", scope);
    String hash =
        sha256(
            StrictJson.standard()
                .write(
                    new ChatSpaceSessionCreateDTO(
                        title, request.groupId(), environment, cwd, agentId, request.contents()),
                    "session creation"));
    var spaceState = spaces.requireMember(actor, space);
    if (receipt(space, sessionId).isPresent()) {
      var replay =
          writes.execute(
              status -> {
                access.lockUse(actor, space, List.of(), true);
                return replay(space, sessionId, threadId, hash, message == null ? null : key);
              });
      if (replay != null) {
        return replay;
      }
    }
    if (spaceState.archivedAt() != null) {
      throw SpaceAccess.spaceArchived();
    }
    if (!access.canUseEnv(actor, environment, space)
        || !access.canUseAgent(actor, agentId, space)) {
      throw DomainException.notFound("session-assets", "Session assets are not available");
    }
    var cwdStamp = requireCwd(environment, cwd);
    var initial =
        Objects.requireNonNull(
            writes.execute(
                status -> {
                  var grant = authorization.lockNewSession(actor, space, environment, cwd, agentId);
                  var agent = resolveAgent(agentId, grant);
                  if (message == null) {
                    TurnPreparation.requireBoundEnvironment(agent, grant.placement());
                  }
                  var selection =
                      message == null
                          ? null
                          : turnPreparation.select(
                              Purpose.MESSAGE,
                              actor,
                              new Target(sessionId, threadId),
                              grant.spaceId(),
                              grant.placement(),
                              agent);
                  return new Preparation(grant, agent, selection);
                }));
    var prepared =
        message == null
            ? null
            : turnPreparation.prepare(Objects.requireNonNull(initial.selection()), cwdStamp);
    return Objects.requireNonNull(
        writes.execute(
            status -> {
              var grant = authorization.lockNewSession(actor, space, environment, cwd, agentId);
              var replay = replay(space, sessionId, threadId, hash, message == null ? null : key);
              if (replay != null) {
                return replay;
              }
              var currentAgent = resolveAgent(agentId, grant);
              String preparation = null;
              if (message != null) {
                if (!initial.grant().equals(grant)) {
                  throw DomainException.conflict(
                      "TURN_SELECTION_CHANGED", "Agent or authorization changed");
                }
                var currentSelection =
                    turnPreparation.select(
                        Purpose.MESSAGE,
                        actor,
                        new Target(sessionId, threadId),
                        grant.spaceId(),
                        grant.placement(),
                        currentAgent);
                preparation = turnPreparation.freeze(prepared, currentSelection);
              } else if (!initial.grant().equals(grant) || !initial.agent().equals(currentAgent)) {
                throw DomainException.conflict(
                    "TURN_SELECTION_CHANGED", "Agent or authorization changed");
              }
              if (message == null) {
                probe.requireCurrent(cwdStamp);
              }
              var opening =
                  message == null
                      ? null
                      : new OpeningTurn(
                          actor,
                          key,
                          currentAgent.executionOverride(),
                          message,
                          AgentRuntimeAdapter.ref(currentAgent),
                          grant.placement(),
                          grant.spaceId(),
                          preparation);
              if (beforeAccept != null) {
                beforeAccept.run();
              }
              var createdResult =
                  createLocked(
                      actor,
                      space,
                      request.groupId(),
                      sessionId,
                      threadId,
                      title,
                      hash,
                      grant.placement(),
                      new BranchSettings(currentAgent.agentId(), currentAgent.executionOverride()),
                      opening,
                      opening == null
                          ? null
                          : limits.resolve(currentAgent.ownerId(), currentAgent.model()));
              if (afterAccept != null) {
                afterAccept.run();
              }
              return createdResult;
            }));
  }

  public TurnReceipt branch(
      UUID actor, UUID space, UUID source, UUID key, ChatSpaceBranchCreateDTO request) {
    return branch(actor, space, source, key, request, null, null);
  }

  public TurnReceipt branch(
      UUID actor,
      UUID space,
      UUID source,
      UUID key,
      ChatSpaceBranchCreateDTO request,
      @Nullable Runnable beforeAccept,
      @Nullable Runnable afterAccept) {
    if (request.agentId() == null
        || (request.expectedHeadEntryId() == null) == (request.turnEndEntryId() == null)) {
      throw DomainException.validation(
          "branch", "An Agent and exactly one source cut are required");
    }
    String title = normalizeTitle(request.title());
    var message =
        new AgentMessage(
            AgentMessageRole.USER,
            HarnessRuntimeRequestMapper.toUserMessageContents(request.contents()));
    UUID newThreadId = id("branch-thread", actor.toString() + source + key);
    var initial =
        Objects.requireNonNull(
            writes.execute(
                status -> {
                  var grant = authorization.lockStart(actor, source, request.agentId(), space);
                  var agent = resolveAgent(request.agentId(), grant);
                  var sourceState = harness.findThreadState(source).orElseThrow();
                  var selection =
                      turnPreparation.select(
                          Purpose.MESSAGE,
                          actor,
                          new Target(sourceState.sessionId(), newThreadId),
                          grant.spaceId(),
                          grant.placement(),
                          agent);
                  return new Preparation(grant, agent, selection);
                }));
    var prepared = turnPreparation.prepare(Objects.requireNonNull(initial.selection()));
    return Objects.requireNonNull(
        writes.execute(
            status -> {
              var grant = authorization.lockBranchStart(actor, source, request.agentId(), space);
              if (!initial.grant().equals(grant)) {
                throw DomainException.conflict(
                    "TURN_SELECTION_CHANGED", "Agent or authorization changed");
              }
              var currentAgent = resolveAgent(request.agentId(), grant);
              var sourceState = harness.findThreadState(source).orElseThrow();
              var currentSelection =
                  turnPreparation.select(
                      Purpose.MESSAGE,
                      actor,
                      new Target(sourceState.sessionId(), newThreadId),
                      grant.spaceId(),
                      grant.placement(),
                      currentAgent);
              var preparation = turnPreparation.freeze(prepared, currentSelection);
              var opening =
                  new OpeningTurn(
                      actor,
                      key,
                      currentAgent.executionOverride(),
                      message,
                      AgentRuntimeAdapter.ref(currentAgent),
                      grant.placement(),
                      grant.spaceId(),
                      preparation);
              boolean replay = harness.findThreadState(newThreadId).isPresent();
              if (beforeAccept != null) {
                beforeAccept.run();
              }
              var receipt =
                  acceptance.createExecutionBranch(
                      source,
                      request.expectedHeadEntryId(),
                      request.turnEndEntryId(),
                      newThreadId,
                      title,
                      opening,
                      limits.resolve(currentAgent.ownerId(), currentAgent.model()));
              if (!replay) {
                spaces.advanceTree(space);
              }
              if (afterAccept != null) {
                afterAccept.run();
              }
              return receipt;
            }));
  }

  HostStamp requireCwd(UUID environment, String cwd) {
    return probe.probe(new EnvironmentId(environment), cwd);
  }

  /** Caller holds the exclusive space guard and all asset qualifications. */
  ChatSpaceSessionCreatedDTO createLocked(
      UUID actor,
      UUID space,
      @Nullable UUID group,
      UUID sessionId,
      UUID threadId,
      String title,
      String hash,
      TurnIdentity.Placement placement,
      BranchSettings settings,
      @Nullable OpeningTurn opening,
      @Nullable Integer imageLimit) {
    requireGroup(space, group);
    int position =
        jdbc.sql(
                """
        select coalesce(max(position) + 1, 0) from chat_space_session
        where space_id = :space and group_id is not distinct from :group
        """)
            .param("space", space)
            .param("group", group)
            .query(Integer.class)
            .single();
    long version = spaces.advanceTree(space);
    UUID commandId = opening == null ? null : opening.idempotencyKey();
    acceptance.createSession(
        sessionId,
        threadId,
        title,
        settings,
        opening,
        id ->
            jdbc.sql(
                    """
            insert into chat_space_session (space_id, group_id, position, session_id,
              environment_id, cwd, created_by_user_id, request_hash,
              created_tree_version)
            values (:space,:group,:position,:session,:environment,:cwd,:actor,:hash,:version)
            """)
                .param("space", space)
                .param("group", group)
                .param("position", position)
                .param("session", id)
                .param("environment", placement.environmentId())
                .param("cwd", placement.cwd())
                .param("actor", actor)
                .param("hash", hash)
                .param("version", version)
                .update(),
        imageLimit,
        space);
    return new ChatSpaceSessionCreatedDTO(sessionId, threadId, Long.toString(version), commandId);
  }

  void requireGroup(UUID space, @Nullable UUID group) {
    if (group != null
        && jdbc.sql("select id from chat_space_group where space_id = :space and id = :group")
            .param("space", space)
            .param("group", group)
            .query(UUID.class)
            .optional()
            .isEmpty()) {
      throw DomainException.notFound("chat-space-group", "Group does not exist");
    }
  }

  private @Nullable ChatSpaceSessionCreatedDTO replay(
      UUID space, UUID session, UUID thread, String hash, @Nullable UUID commandId) {
    var original = receipt(space, session).orElse(null);
    if (original == null) {
      return null;
    }
    if (!hash.equals(original.requestHash())) {
      throw DomainException.conflict(
          "IDEMPOTENCY_KEY_REUSED", "Creation key already used for a different request");
    }
    return new ChatSpaceSessionCreatedDTO(
        session, thread, Long.toString(original.createdTreeVersion()), commandId);
  }

  private Optional<Receipt> receipt(UUID space, UUID session) {
    return jdbc.sql(
            """
        select request_hash, created_tree_version
        from chat_space_session where space_id = :space and session_id = :session
        """)
        .param("space", space)
        .param("session", session)
        .query(Receipt.class)
        .optional();
  }

  static UUID id(String kind, String scope) {
    return UUID.nameUUIDFromBytes(
        ("chat-space:" + kind + ":" + scope).getBytes(StandardCharsets.UTF_8));
  }

  static String sha256(String value) {
    return Sha256.hex(value.getBytes(StandardCharsets.UTF_8));
  }

  private static String normalizeTitle(String title) {
    try {
      return Names.normalize(title);
    } catch (IllegalArgumentException | NullPointerException invalid) {
      throw DomainException.validation("title", "Invalid session title");
    }
  }

  private record Receipt(String requestHash, long createdTreeVersion) {}

  private AgentRuntime resolveAgent(UUID agentId, HarnessTurnAuthorization.Grant grant) {
    AgentRuntime agent = agentRuntimes.resolve(agentId, null);
    if (!agent.ownerId().equals(grant.agentOwnerId())) {
      throw DomainException.conflict("ASSET_OWNER_CHANGED", "Agent authorization changed");
    }
    return agent;
  }

  private record Preparation(
      HarnessTurnAuthorization.Grant grant,
      AgentRuntime agent,
      TurnPreparation.@Nullable Selection selection) {}
}
