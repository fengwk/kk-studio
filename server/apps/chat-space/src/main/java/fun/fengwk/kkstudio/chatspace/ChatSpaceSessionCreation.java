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
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.Names;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.model.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.harness.AgentRuntimeAdapter;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Asset;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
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
import java.util.regex.Pattern;

/** Coordinates host preparation, immutable placement and Harness root admission. */
@Service
public class ChatSpaceSessionCreation {
  static final String WORKSPACE_COMMIT_UNAVAILABLE = "WORKSPACE_COMMIT_UNAVAILABLE";
  private static final Pattern COMMIT_SHA = Pattern.compile("(?:[0-9a-f]{40}|[0-9a-f]{64})");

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
  private final ThreadOperationAdmission threadOperations;
  private final TransactionTemplate writes;
  private final EnvironmentHostQueries hostQueries;
  private final ObjectProvider<HostWorkspace> hostWorkspaces;
  private final WorkspaceVersions workspaceVersions;
  private final ThreadWorkspaces workspaces;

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
      PlatformTransactionManager transactions,
      EnvironmentHostQueries hostQueries,
      ObjectProvider<HostWorkspace> hostWorkspaces,
      WorkspaceVersions workspaceVersions,
      ThreadWorkspaces workspaces,
      ThreadOperationAdmission threadOperations) {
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
    this.writes = new TransactionTemplate(transactions);
    this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.hostQueries = hostQueries;
    this.hostWorkspaces = hostWorkspaces;
    this.workspaceVersions = workspaceVersions;
    this.workspaces = workspaces;
    this.threadOperations = threadOperations;
  }

  private record InitialAccess(UUID environmentOwnerId, AgentRuntime agent) {}

  private record BranchSource(
      HarnessTurnAuthorization.Grant grant,
      ThreadWorkspaces.Directory directory,
      @Nullable AgentRuntime agent,
      @Nullable UUID sourceHead,
      @Nullable TurnReceipt replay) {}

  private record BranchFingerprint(
      UUID actorId,
      UUID sourceThreadId,
      UUID branchThreadId,
      String title,
      @Nullable UUID expectedHeadEntryId,
      @Nullable UUID turnEndEntryId,
      UUID agentId,
      List<HarnessUserMessageContentDTO> contents,
      boolean useCurrentFiles) {}

  private record BranchFiles(
      String cwd, @Nullable String initialCommit, @Nullable HostStamp stamp) {}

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
    if (request == null || key == null) {
      throw DomainException.validation("session", "Session request and key are required");
    }
    String title = normalizeTitle(request.title());
    UUID environment = request.environmentId();
    UUID agentId = request.agentId();
    WorkspaceMode mode = request.workspaceMode();
    String requestedCwd = request.cwd();
    if (environment == null || agentId == null || mode == null) {
      throw DomainException.validation(
          "session", "Environment, workspaceMode and Agent are required");
    }
    if (mode == WorkspaceMode.MANAGED && requestedCwd != null) {
      throw DomainException.validation("cwd", "MANAGED sessions do not accept a directory");
    }
    if (mode == WorkspaceMode.EXISTING && (requestedCwd == null || requestedCwd.isBlank())) {
      throw DomainException.validation("cwd", "EXISTING sessions require a directory");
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
    ChatSpaceSessionCreateDTO fingerprintRequest =
        new ChatSpaceSessionCreateDTO(
            title, request.groupId(), environment, requestedCwd, mode, agentId, request.contents());
    String hash = sha256(StrictJson.standard().write(fingerprintRequest, "session creation"));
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
    HostStamp cwdStamp =
        mode == WorkspaceMode.EXISTING
            ? requireCwd(environment, requestedCwd)
            : readyHost(environment);
    var initial =
        Objects.requireNonNull(
            writes.execute(
                status -> {
                  var grants =
                      access.lockUse(
                          actor,
                          space,
                          List.of(
                              new Asset(AssetKind.ENVIRONMENT, environment),
                              new Asset(AssetKind.AGENT, agentId)),
                          true);
                  requireGroup(space, request.groupId());
                  UUID environmentOwner =
                      qualificationOwner(grants, AssetKind.ENVIRONMENT, environment);
                  UUID agentOwner = qualificationOwner(grants, AssetKind.AGENT, agentId);
                  AgentRuntime agent = resolveAgent(agentId, agentOwner);
                  return new InitialAccess(environmentOwner, agent);
                }));

    String actualCwd = requestedCwd;
    String initialCommit = null;
    if (mode == WorkspaceMode.MANAGED) {
      HostWorkspace hostWorkspace = requireHostWorkspace(cwdStamp);
      HostWorkspace.Checkout checkout =
          hostWorkspace.prepare(new HostWorkspace.Target(cwdStamp, sessionId, threadId));
      actualCwd = checkoutDirectory(checkout);
      initialCommit = checkoutCommit(checkout);
    }
    TurnIdentity.Placement initialPlacement =
        new TurnIdentity.Placement(
            environment, initial.environmentOwnerId(), Objects.requireNonNull(actualCwd));
    if (message == null) {
      TurnPreparation.requireBoundEnvironment(initial.agent(), initialPlacement);
    }
    var selection =
        message == null
            ? null
            : Objects.requireNonNull(
                writes.execute(
                    status ->
                        turnPreparation.select(
                            Purpose.MESSAGE,
                            actor,
                            new Target(sessionId, threadId),
                            space,
                            initialPlacement,
                            initial.agent())));
    var prepared = selection == null ? null : turnPreparation.prepare(selection, cwdStamp);
    final String placementCwd = actualCwd;
    final String rootCommit = initialCommit;

    return Objects.requireNonNull(
        writes.execute(
            status -> {
              var grant =
                  authorization.lockNewSession(actor, space, environment, placementCwd, agentId);
              var replay = replay(space, sessionId, threadId, hash, message == null ? null : key);
              if (replay != null) {
                return replay;
              }
              var currentAgent = resolveAgent(agentId, grant.agentOwnerId());
              String preparation = null;
              if (!initial.environmentOwnerId().equals(grant.placement().environmentOwnerId())
                  || !initial.agent().equals(currentAgent)) {
                throw DomainException.conflict(
                    "TURN_SELECTION_CHANGED", "Agent or authorization changed");
              }
              if (message != null) {
                var currentSelection =
                    turnPreparation.select(
                        Purpose.MESSAGE,
                        actor,
                        new Target(sessionId, threadId),
                        grant.spaceId(),
                        grant.placement(),
                        currentAgent);
                preparation = turnPreparation.freeze(prepared, currentSelection);
              } else {
                hostQueries.requireCurrent(cwdStamp);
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
                      mode,
                      rootCommit,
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
    if (request == null
        || key == null
        || request.agentId() == null
        || request.contents() == null
        || (request.expectedHeadEntryId() == null) == (request.turnEndEntryId() == null)) {
      throw DomainException.validation(
          "branch", "An Agent, contents and exactly one source cut are required");
    }
    if (request.expectedHeadEntryId() != null && request.useCurrentFiles()) {
      throw DomainException.validation(
          "useCurrentFiles", "Only a historical turn-end cut accepts useCurrentFiles");
    }
    String title = normalizeTitle(request.title());
    var message =
        new AgentMessage(
            AgentMessageRole.USER,
            HarnessRuntimeRequestMapper.toUserMessageContents(request.contents()));
    UUID branchThread = id("branch-thread", actor.toString() + source + key);
    String branchHash = branchRequestHash(actor, source, branchThread, title, request);
    var initial =
        Objects.requireNonNull(
            writes.execute(
                status -> {
                  var grant = authorization.lockStart(actor, source, request.agentId(), space);
                  var directory =
                      workspaces.find(source).orElseThrow(() -> DomainException.notFound("thread"));
                  if (!grant.placement().environmentId().equals(directory.environmentId())) {
                    throw DomainException.conflict(
                        "TURN_PLACEMENT_CHANGED", "Source environment changed");
                  }
                  if (directory.mode() == WorkspaceMode.EXISTING && request.useCurrentFiles()) {
                    throw DomainException.validation(
                        "useCurrentFiles", "EXISTING workspaces do not select file versions");
                  }
                  var existing = harness.findThreadState(branchThread).orElse(null);
                  if (existing != null) {
                    if (!directory.sessionId().equals(existing.sessionId())
                        || !branchHash.equals(existing.creationRequestHash())) {
                      throw DomainException.conflict(
                          HarnessConflictReason.IDEMPOTENCY_KEY_REUSED.name(),
                          "Branch creation key was used with different parameters");
                    }
                    TurnReceipt receipt =
                        harness
                            .findTurnReceipt(branchThread, key)
                            .orElseThrow(
                                () ->
                                    DomainException.conflict(
                                        HarnessConflictReason.IDEMPOTENCY_KEY_REUSED.name(),
                                        "Branch thread has no accepted command for this key"));
                    return new BranchSource(grant, directory, null, null, receipt);
                  }

                  var sourceState =
                      harness
                          .findThreadState(source)
                          .orElseThrow(() -> DomainException.notFound("thread"));
                  UUID selectedCut =
                      request.expectedHeadEntryId() != null
                          ? request.expectedHeadEntryId()
                          : request.turnEndEntryId();
                  if (!directory.sessionId().equals(sourceState.sessionId())) {
                    throw DomainException.notFound(
                        "thread", "Public source thread changed session");
                  }
                  if (request.expectedHeadEntryId() != null
                      && !request.expectedHeadEntryId().equals(sourceState.headEntryId())) {
                    throw conflict(
                        HarnessConflictReason.TURN_HEAD_CHANGED, "Source Thread head changed");
                  }
                  threadOperations.requireFree(source);
                  boolean validCut = harness.isTurnEndOnPath(source, selectedCut);
                  if (!validCut) {
                    throw conflict(
                        HarnessConflictReason.INVALID_TURN_END,
                        "Branch cut is not a TURN_END on the source path");
                  }
                  if (directory.mode() == WorkspaceMode.MANAGED
                      && request.expectedHeadEntryId() != null
                      && !isSourceIdleAndSettled(source)) {
                    throw conflict(HarnessConflictReason.TURN_BUSY, "Source has active execution");
                  }
                  var agent = resolveAgent(request.agentId(), grant.agentOwnerId());
                  return new BranchSource(grant, directory, agent, sourceState.headEntryId(), null);
                }));
    if (initial.replay() != null) {
      return initial.replay();
    }
    AgentRuntime sourceAgent = Objects.requireNonNull(initial.agent());
    UUID sessionId = initial.directory().sessionId();
    UUID baselineHead = Objects.requireNonNull(initial.sourceHead());
    WorkspaceMode mode = initial.directory().mode();
    boolean stableHead = mode == WorkspaceMode.MANAGED && request.expectedHeadEntryId() != null;
    BranchFiles files;
    if (mode == WorkspaceMode.EXISTING) {
      files = new BranchFiles(initial.directory().cwd(), null, null);
    } else {
      HostStamp stamp = readyHost(initial.directory().environmentId());
      HostWorkspace hostWorkspace = requireHostWorkspace(stamp);
      var target = new HostWorkspace.Target(stamp, sessionId, branchThread);
      HostWorkspace.Checkout checkout = null;
      if (request.turnEndEntryId() != null) {
        String historical =
            workspaceVersions.findCommit(sessionId, request.turnEndEntryId()).orElse(null);
        if (historical != null) {
          try {
            checkout = hostWorkspace.fork(target, historical);
          } catch (DomainException failure) {
            if (!request.useCurrentFiles()
                || !WORKSPACE_COMMIT_UNAVAILABLE.equals(failure.reason())) {
              throw failure;
            }
          }
        } else if (!request.useCurrentFiles()) {
          throw DomainException.conflict(
              WORKSPACE_COMMIT_UNAVAILABLE, "Workspace commit is unavailable");
        }
      }
      if (checkout == null) {
        requireStableSource(actor, space, source, request.agentId(), baselineHead);
        String currentCommit =
            snapshotCurrent(
                hostWorkspace, new HostWorkspace.Target(stamp, sessionId, source), branchThread);
        checkout = hostWorkspace.fork(target, currentCommit);
        stableHead = true;
      }
      files = new BranchFiles(checkoutDirectory(checkout), checkoutCommit(checkout), stamp);
    }

    boolean checkStableHead = stableHead;
    TurnIdentity.Placement branchPlacement =
        new TurnIdentity.Placement(
            initial.grant().placement().environmentId(),
            initial.grant().placement().environmentOwnerId(),
            files.cwd());
    var selection =
        Objects.requireNonNull(
            writes.execute(
                status ->
                    turnPreparation.select(
                        Purpose.MESSAGE,
                        actor,
                        new Target(sessionId, branchThread),
                        initial.grant().spaceId(),
                        branchPlacement,
                        sourceAgent)));
    var prepared = turnPreparation.prepare(selection, files.stamp());

    return Objects.requireNonNull(
        writes.execute(
            status -> {
              var grant = authorization.lockBranchStart(actor, source, request.agentId(), space);
              if (!initial.grant().equals(grant)) {
                throw DomainException.conflict(
                    "TURN_SELECTION_CHANGED", "Agent or authorization changed");
              }
              var currentDirectory =
                  workspaces.find(source).orElseThrow(() -> DomainException.notFound("thread"));
              if (!initial.directory().equals(currentDirectory)) {
                throw DomainException.conflict(
                    "TURN_PLACEMENT_CHANGED", "Source workspace changed");
              }
              if (files.stamp() != null) {
                hostQueries.requireCurrent(files.stamp());
              }
              if (checkStableHead) {
                requireSourceHeadAndIdle(source, baselineHead);
              }
              var currentAgent = resolveAgent(request.agentId(), grant.agentOwnerId());
              var currentSelection =
                  turnPreparation.select(
                      Purpose.MESSAGE,
                      actor,
                      new Target(sessionId, branchThread),
                      grant.spaceId(),
                      branchPlacement,
                      currentAgent);
              var preparation = turnPreparation.freeze(prepared, currentSelection);
              boolean replay = harness.findThreadState(branchThread).isPresent();
              if (!replay) {
                threadOperations.requireFreeForBranch(source);
              }
              var opening =
                  new OpeningTurn(
                      actor,
                      key,
                      currentAgent.executionOverride(),
                      message,
                      AgentRuntimeAdapter.ref(currentAgent),
                      branchPlacement,
                      grant.spaceId(),
                      preparation);
              if (beforeAccept != null) {
                beforeAccept.run();
              }
              var receipt =
                  acceptance.createExecutionBranch(
                      source,
                      request.expectedHeadEntryId(),
                      request.turnEndEntryId(),
                      branchThread,
                      title,
                      opening,
                      limits.resolve(currentAgent.ownerId(), currentAgent.model()),
                      branchHash);
              if (mode == WorkspaceMode.MANAGED && !replay) {
                insertManagedThreadWorkspace(
                    jdbc, sessionId, branchThread, files.cwd(), files.initialCommit());
              }
              if (!replay) {
                spaces.advanceTree(space);
              }
              if (afterAccept != null) {
                afterAccept.run();
              }
              return receipt;
            }));
  }

  private void requireStableSource(
      UUID actor, UUID space, UUID source, UUID agentId, UUID baselineHead) {
    writes.executeWithoutResult(
        status -> {
          authorization.lockStart(actor, source, agentId, space);
          requireSourceHeadAndIdle(source, baselineHead);
        });
  }

  private void requireSourceHeadAndIdle(UUID source, UUID baselineHead) {
    ThreadState current =
        harness.findThreadState(source).orElseThrow(() -> DomainException.notFound("thread"));
    if (!baselineHead.equals(current.headEntryId())) {
      throw conflict(HarnessConflictReason.TURN_HEAD_CHANGED, "Source Thread head changed");
    }
    if (!isSourceIdleAndSettled(source)) {
      throw conflict(HarnessConflictReason.TURN_BUSY, "Source has active execution or checkpoint");
    }
  }

  private boolean isSourceIdleAndSettled(UUID source) {
    return harness.isTreeConverged(source) && !workspaceVersions.isPending(source);
  }

  private static DomainException conflict(HarnessConflictReason reason, String detail) {
    return DomainException.conflict(reason.name(), detail);
  }

  static String branchRequestHash(
      UUID actor, UUID source, UUID branchThread, String title, ChatSpaceBranchCreateDTO request) {
    var intent =
        new BranchFingerprint(
            actor,
            source,
            branchThread,
            title,
            request.expectedHeadEntryId(),
            request.turnEndEntryId(),
            request.agentId(),
            request.contents(),
            request.useCurrentFiles());
    return sha256(StrictJson.standard().write(intent, "branch creation"));
  }

  private String snapshotCurrent(
      HostWorkspace workspace, HostWorkspace.Target sourceTarget, UUID operationId) {
    String commit = workspace.snapshot(sourceTarget, operationId);
    if (commit == null || !COMMIT_SHA.matcher(commit).matches()) {
      throw EnvironmentHostQueries.unavailable("Workspace snapshot returned an invalid commit");
    }
    return commit;
  }

  HostStamp requireCwd(UUID environment, String cwd) {
    return probe.probe(new EnvironmentId(environment), cwd);
  }

  HostStamp readyHost(UUID environment) {
    return hostQueries
        .ready(EnvironmentId.of(environment))
        .orElseThrow(
            () -> DomainException.conflict("ENVIRONMENT_OFFLINE", "Environment is offline"));
  }

  private HostWorkspace requireHostWorkspace(HostStamp stamp) {
    HostWorkspace workspace = hostWorkspaces.getIfAvailable();
    if (workspace == null || !workspace.available(stamp)) {
      throw EnvironmentHostQueries.unavailable("Managed workspace is not supported by this host");
    }
    return workspace;
  }

  private static String checkoutDirectory(HostWorkspace.Checkout checkout) {
    if (checkout == null || checkout.directory() == null || checkout.directory().isBlank()) {
      throw EnvironmentHostQueries.unavailable("Workspace preparation returned no directory");
    }
    return checkout.directory();
  }

  private static String checkoutCommit(HostWorkspace.Checkout checkout) {
    if (checkout == null
        || checkout.commit() == null
        || !COMMIT_SHA.matcher(checkout.commit()).matches()) {
      throw EnvironmentHostQueries.unavailable("Workspace preparation returned an invalid commit");
    }
    return checkout.commit();
  }

  private static UUID qualificationOwner(
      List<SpaceAccess.Qualification> grants, AssetKind kind, UUID id) {
    return grants.stream()
        .filter(grant -> grant.asset().kind() == kind && grant.asset().id().equals(id))
        .map(SpaceAccess.Qualification::ownerId)
        .findFirst()
        .orElseThrow(() -> DomainException.notFound("session-assets", "Asset is not available"));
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
      WorkspaceMode mode,
      @Nullable String initialCommit,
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
              environment_id, cwd, workspace_mode, created_by_user_id, request_hash,
              created_tree_version)
            values (:space,:group,:position,:session,:environment,:cwd,:mode,:actor,:hash,:version)
            """)
                .param("space", space)
                .param("group", group)
                .param("position", position)
                .param("session", id)
                .param("environment", placement.environmentId())
                .param("cwd", mode == WorkspaceMode.MANAGED ? null : placement.cwd())
                .param("mode", mode.name())
                .param("actor", actor)
                .param("hash", hash)
                .param("version", version)
                .update(),
        imageLimit,
        space);
    if (mode == WorkspaceMode.MANAGED) {
      insertManagedThreadWorkspace(jdbc, sessionId, threadId, placement.cwd(), initialCommit);
    }
    return new ChatSpaceSessionCreatedDTO(sessionId, threadId, Long.toString(version), commandId);
  }

  static void insertManagedThreadWorkspace(
      JdbcClient jdbc, UUID sessionId, UUID threadId, String cwd, @Nullable String initialCommit) {
    jdbc.sql(
            """
        insert into chat_space_thread_workspace (session_id, thread_id, cwd, initial_commit)
        values (:session, :thread, :cwd, :commit)
        """)
        .param("session", sessionId)
        .param("thread", threadId)
        .param("cwd", cwd)
        .param("commit", Objects.requireNonNull(initialCommit, "initialCommit"))
        .update();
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
    } catch (IllegalArgumentException invalid) {
      throw DomainException.validation("title", invalid.getMessage());
    }
  }

  private AgentRuntime resolveAgent(UUID agentId, UUID agentOwnerId) {
    AgentRuntime agent = agentRuntimes.resolve(agentId, null);
    if (!agent.ownerId().equals(agentOwnerId)) {
      throw DomainException.conflict("ASSET_OWNER_CHANGED", "Agent owner changed");
    }
    return agent;
  }

  private record Receipt(String requestHash, long createdTreeVersion) {}
}
