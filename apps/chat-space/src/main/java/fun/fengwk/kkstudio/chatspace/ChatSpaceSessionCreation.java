package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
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
import fun.fengwk.kkstudio.harness.api.Names;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.harness.http.HarnessRuntimeRequestMapper;
import fun.fengwk.kkstudio.platform.harness.task.BuiltinHostPreparation;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.orchestration.SessionInitialSettings;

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
  private final ChatSpaceAccess access;
  private final HarnessTurnAuthorization authorization;
  private final ObjectProvider<SessionInitialSettings> settings;
  private final ObjectProvider<BuiltinHostPreparation> host;
  private final ObjectProvider<HarnessCommandAcceptanceOrchestrator> acceptance;
  private final ObjectProvider<HarnessRuntime> harness;
  private final ObjectProvider<ModelImageCountLimitResolver> limits;
  private final JdbcClient jdbc;
  private final TransactionTemplate writes;

  public ChatSpaceSessionCreation(
      ChatSpaceService spaces,
      SessionCwdProbe probe,
      ChatSpaceAccess access,
      HarnessTurnAuthorization authorization,
      ObjectProvider<SessionInitialSettings> settings,
      ObjectProvider<BuiltinHostPreparation> host,
      ObjectProvider<HarnessCommandAcceptanceOrchestrator> acceptance,
      ObjectProvider<HarnessRuntime> harness,
      ObjectProvider<ModelImageCountLimitResolver> limits,
      JdbcClient jdbc,
      PlatformTransactionManager transactions) {
    this.spaces = spaces;
    this.probe = probe;
    this.access = access;
    this.authorization = authorization;
    this.settings = settings;
    this.host = host;
    this.acceptance = acceptance;
    this.harness = harness;
    this.limits = limits;
    this.jdbc = jdbc;
    writes = new TransactionTemplate(transactions);
    writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public ChatSpaceSessionCreatedDTO create(
      UUID actor, UUID space, UUID key, ChatSpaceSessionCreateDTO request) {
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
    spaces.requireMember(actor, space);
    if (receipt(space, sessionId).isPresent()) {
      var replay =
          writes.execute(
              status -> {
                access.lockUse(actor, space, List.of(), true);
                return replay(space, sessionId, threadId, hash);
              });
      if (replay != null) {
        return replay;
      }
    }
    if (!access.canUseEnv(actor, environment, space)
        || !access.canUseAgent(actor, agentId, space)) {
      throw DomainException.notFound("session-assets", "Session assets are not available");
    }
    requireCwd(environment, cwd);
    var initial =
        Objects.requireNonNull(
            writes.execute(
                status -> {
                  var grant = authorization.lockNewSession(actor, space, environment, cwd, agentId);
                  return new Preparation(
                      grant, settings.getObject().resolve(agentId, grant.agentOwnerId(), null));
                }));
    var prepared =
        message == null
            ? initial.agent()
            : host.getObject().prepare(initial.agent(), initial.grant().placement());
    return Objects.requireNonNull(
        writes.execute(
            status -> {
              var grant = authorization.lockNewSession(actor, space, environment, cwd, agentId);
              var replay = replay(space, sessionId, threadId, hash);
              if (replay != null) {
                return replay;
              }
              if (!initial.grant().equals(grant)
                  || !initial
                      .agent()
                      .equals(settings.getObject().resolve(agentId, grant.agentOwnerId(), null))) {
                throw DomainException.conflict(
                    "TURN_SELECTION_CHANGED", "Agent or authorization changed");
              }
              var opening =
                  message == null
                      ? null
                      : new OpeningTurn(
                          actor,
                          key,
                          null,
                          message,
                          prepared,
                          grant.placement(),
                          grant.authorizationSource());
              return createLocked(
                  actor,
                  space,
                  request.groupId(),
                  sessionId,
                  threadId,
                  title,
                  hash,
                  grant.placement(),
                  prepared.settings(),
                  opening,
                  opening == null ? null : limits.getObject().resolve(prepared));
            }));
  }

  public TurnReceipt branch(
      UUID actor, UUID space, UUID source, UUID key, ChatSpaceBranchCreateDTO request) {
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
    var initial =
        Objects.requireNonNull(
            writes.execute(
                status -> {
                  var grant = authorization.lockStart(actor, source, request.agentId(), space);
                  return new Preparation(
                      grant,
                      settings.getObject().resolve(request.agentId(), grant.agentOwnerId(), null));
                }));
    var prepared = host.getObject().prepare(initial.agent(), initial.grant().placement());
    return Objects.requireNonNull(
        writes.execute(
            status -> {
              var grant = authorization.lockBranchStart(actor, source, request.agentId(), space);
              if (!initial.grant().equals(grant)
                  || !initial
                      .agent()
                      .equals(
                          settings
                              .getObject()
                              .resolve(request.agentId(), grant.agentOwnerId(), null))) {
                throw DomainException.conflict(
                    "TURN_SELECTION_CHANGED", "Agent or authorization changed");
              }
              var opening =
                  new OpeningTurn(
                      actor,
                      key,
                      null,
                      message,
                      prepared,
                      grant.placement(),
                      grant.authorizationSource());
              UUID branchThread = id("branch-thread", actor.toString() + source + key);
              boolean replay = harness.getObject().findThreadState(branchThread).isPresent();
              var receipt =
                  acceptance
                      .getObject()
                      .createExecutionBranch(
                          source,
                          request.expectedHeadEntryId(),
                          request.turnEndEntryId(),
                          branchThread,
                          title,
                          opening,
                          limits.getObject().resolve(prepared));
              if (!replay) {
                spaces.advanceTree(space);
              }
              return receipt;
            }));
  }

  void requireCwd(UUID environment, String cwd) {
    SessionCwdProbe.Outcome outcome;
    try {
      outcome = probe.probe(new EnvironmentId(environment), cwd);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw DomainException.conflict("CWD_PROBE_FAILED", "Working directory check was interrupted");
    }
    switch (outcome) {
      case VALID -> {}
      case OFFLINE -> throw DomainException.conflict(
          "ENVIRONMENT_OFFLINE", "Environment is offline");
      case INVALID_CWD -> throw DomainException.validation(
          "cwd", "Expected an existing absolute directory");
      case FAILED -> throw DomainException.conflict(
          "CWD_PROBE_FAILED", "Could not check the working directory");
    }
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
        select coalesce(max(position) + 1, 0) from chat_space_item
        where chat_space_id = :space and group_id is not distinct from :group
        """)
            .param("space", space)
            .param("group", group)
            .query(Integer.class)
            .single();
    long version = spaces.advanceTree(space);
    UUID commandId = opening == null ? null : opening.idempotencyKey();
    acceptance
        .getObject()
        .createSession(
            sessionId,
            threadId,
            title,
            settings,
            opening,
            id ->
                jdbc.sql(
                        """
            insert into chat_space_item (chat_space_id, group_id, position, harness_session_id,
              environment_id, cwd, created_by_user_id, create_request_hash,
              created_tree_version, initial_command_id)
            values (:space,:group,:position,:session,:environment,:cwd,:actor,:hash,:version,:command)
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
                    .param("command", commandId)
                    .update(),
            imageLimit,
            space);
    return new ChatSpaceSessionCreatedDTO(sessionId, threadId, Long.toString(version), commandId);
  }

  void requireGroup(UUID space, @Nullable UUID group) {
    if (group != null
        && jdbc.sql("select id from chat_space_group where chat_space_id = :space and id = :group")
            .param("space", space)
            .param("group", group)
            .query(UUID.class)
            .optional()
            .isEmpty()) {
      throw DomainException.notFound("chat-space-group", "Group does not exist");
    }
  }

  private @Nullable ChatSpaceSessionCreatedDTO replay(
      UUID space, UUID session, UUID thread, String hash) {
    var original = receipt(space, session).orElse(null);
    if (original == null) {
      return null;
    }
    if (!hash.equals(original.createRequestHash())) {
      throw DomainException.conflict(
          "IDEMPOTENCY_KEY_REUSED", "Creation key already used for a different request");
    }
    return new ChatSpaceSessionCreatedDTO(
        session, thread, Long.toString(original.createdTreeVersion()), original.initialCommandId());
  }

  private Optional<Receipt> receipt(UUID space, UUID session) {
    return jdbc.sql(
            """
        select create_request_hash, created_tree_version, initial_command_id
        from chat_space_item where chat_space_id = :space and harness_session_id = :session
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

  private record Receipt(
      String createRequestHash, long createdTreeVersion, @Nullable UUID initialCommandId) {}

  private record Preparation(
      HarnessTurnAuthorization.Grant grant, TurnIdentity.AgentSnapshot agent) {}
}
