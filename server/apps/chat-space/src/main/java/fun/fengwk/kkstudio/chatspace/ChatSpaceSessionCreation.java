package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.chatspace.ChatSpaceCreations.CheckoutIntent;
import fun.fengwk.kkstudio.chatspace.ChatSpaceCreations.Kind;
import fun.fengwk.kkstudio.chatspace.ChatSpaceCreations.Reservation;
import fun.fengwk.kkstudio.chatspace.ChatSpaceCreations.State;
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
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.model.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Checkout;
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
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Coordinates host preparation, immutable placement and Harness root admission. */
@Service
public class ChatSpaceSessionCreation {
  static final String WORKSPACE_COMMIT_UNAVAILABLE = "WORKSPACE_COMMIT_UNAVAILABLE";
  private static final Pattern COMMIT_SHA = Pattern.compile("(?:[0-9a-f]{40}|[0-9a-f]{64})");

  private final ChatSpaceCreations creations;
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
      ThreadOperationAdmission threadOperations,
      ChatSpaceCreations creations) {
    this.creations = creations;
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

  private record InitialAccess(
      Reservation reservation, Long environmentOwnerId, AgentRuntime agent) {}

  private record BranchSource(
      Reservation reservation,
      HarnessTurnAuthorization.Grant grant,
      ThreadWorkspaces.Directory directory,
      @Nullable AgentRuntime agent,
      @Nullable Long sourceHead,
      @Nullable TurnReceipt replay) {}

  private record BranchFingerprint(
      Long actorId,
      Long sourceThreadId,
      String title,
      @Nullable Long expectedHeadEntryId,
      @Nullable Long turnEndEntryId,
      Long agentId,
      List<HarnessUserMessageContentDTO> contents,
      boolean useCurrentFiles) {}

  private record BranchFiles(
      String cwd, @Nullable String initialCommit, @Nullable HostStamp stamp) {}

  public ChatSpaceSessionCreatedDTO create(
      Long actor, Long space, UUID key, ChatSpaceSessionCreateDTO request) {
    return create(actor, space, key, request, null, null);
  }

  public ChatSpaceSessionCreatedDTO create(
      Long actor,
      Long space,
      UUID key,
      ChatSpaceSessionCreateDTO request,
      @Nullable Consumer<Long> beforeAccept,
      @Nullable Consumer<Long> afterAccept) {
    ChatSpaceCreations.requireOutsideTransaction();
    if (request == null || key == null) {
      throw DomainException.validation("session", "Session request and key are required");
    }
    String title = normalizeTitle(request.title());
    Long environment = request.environmentId();
    Long agentId = request.agentId();
    WorkspaceMode mode = request.workspaceMode();
    String requestedCwd = request.cwd();
    if (environment == null
        || environment <= 0
        || agentId == null
        || agentId <= 0
        || mode == null
        || (request.groupId() != null && request.groupId() <= 0)) {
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
    ChatSpaceSessionCreateDTO fingerprintRequest =
        new ChatSpaceSessionCreateDTO(
            title, request.groupId(), environment, requestedCwd, mode, agentId, request.contents());
    String hash = sha256(StrictJson.standard().write(fingerprintRequest, "session creation"));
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
                  var reservation =
                      creations.reserve(
                          space,
                          actor,
                          Kind.SESSION,
                          space,
                          key,
                          hash,
                          null,
                          mode == WorkspaceMode.MANAGED ? environment : null);
                  if (reservation.state() == State.ACCEPTED) {
                    requireVisible(reservation);
                  } else {
                    requireGroup(space, request.groupId());
                  }
                  Long environmentOwner =
                      qualificationOwner(grants, AssetKind.ENVIRONMENT, environment);
                  Long agentOwner = qualificationOwner(grants, AssetKind.AGENT, agentId);
                  AgentRuntime agent = resolveAgent(agentId, agentOwner);
                  if (agent.agent().config() instanceof AgentConfig.Local local
                      && !environment.equals(local.environmentId())) {
                    throw DomainException.conflict(
                        "LOCAL_ENVIRONMENT_MISMATCH",
                        "Local Agent is bound to another Environment");
                  }
                  if (beforeAccept != null) {
                    beforeAccept.accept(reservation.threadId());
                  }
                  return new InitialAccess(reservation, environmentOwner, agent);
                }));

    var reservation = initial.reservation();
    Long sessionId = reservation.sessionId();
    Long threadId = reservation.threadId();
    if (reservation.state() == State.ACCEPTED) {
      return new ChatSpaceSessionCreatedDTO(sessionId, threadId);
    }
    boolean hostWriteStarted = false;
    try {
      creations.requireOwned(reservation);
      HostStamp cwdStamp =
          mode == WorkspaceMode.EXISTING
              ? requireCwd(environment, requestedCwd)
              : readyHost(environment);
      String actualCwd = requestedCwd;
      String initialCommit = null;
      if (mode == WorkspaceMode.MANAGED) {
        HostWorkspace hostWorkspace = requireHostWorkspace(cwdStamp, reservation);
        hostWriteStarted = true;
        Checkout checkout =
            prepareCheckout(creations, reservation, hostWorkspace, cwdStamp, null, null, false);
        actualCwd = checkoutDirectory(checkout);
        initialCommit = checkoutCommit(checkout);
      }
      TurnIdentity.Placement initialPlacement =
          new TurnIdentity.Placement(
              environment, initial.environmentOwnerId(), Objects.requireNonNull(actualCwd));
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
      if (selection != null) {
        creations.requireOwned(reservation);
      }
      var prepared = selection == null ? null : turnPreparation.prepare(selection, cwdStamp);
      final String placementCwd = actualCwd;
      final String rootCommit = initialCommit;

      return Objects.requireNonNull(
          writes.execute(
              status -> {
                var grant =
                    authorization.lockNewSession(actor, space, environment, placementCwd, agentId);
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
                  beforeAccept.accept(threadId);
                }
                var createdResult =
                    createLocked(
                        actor,
                        space,
                        request.groupId(),
                        sessionId,
                        threadId,
                        title,
                        mode,
                        rootCommit,
                        grant.placement(),
                        new BranchSettings(
                            currentAgent.agentId(), currentAgent.executionOverride()),
                        opening,
                        opening == null
                            ? null
                            : limits.resolve(currentAgent.ownerId(), currentAgent.model()));
                if (afterAccept != null) {
                  afterAccept.accept(threadId);
                }
                creations.markAccepted(reservation);
                return createdResult;
              }));
    } catch (DomainException failure) {
      if (!hostWriteStarted && !reservation.recovering()) {
        abort(reservation, failure);
      }
      throw failure;
    }
  }

  public TurnReceipt branch(
      Long actor, Long space, Long source, UUID key, ChatSpaceBranchCreateDTO request) {
    return branch(actor, space, source, key, request, null, null, null);
  }

  public TurnReceipt branch(
      Long actor,
      Long space,
      Long source,
      UUID key,
      ChatSpaceBranchCreateDTO request,
      @Nullable Consumer<Long> beforePrepare,
      @Nullable Consumer<Long> beforeAccept,
      @Nullable Consumer<Long> afterAccept) {
    ChatSpaceCreations.requireOutsideTransaction();
    if (request == null
        || key == null
        || request.agentId() == null
        || request.agentId() <= 0
        || (request.expectedHeadEntryId() != null && request.expectedHeadEntryId() <= 0)
        || (request.turnEndEntryId() != null && request.turnEndEntryId() <= 0)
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
    String branchHash = branchRequestHash(actor, source, title, request);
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
                  var reservation =
                      creations.reserve(
                          space,
                          actor,
                          Kind.BRANCH,
                          source,
                          key,
                          branchHash,
                          directory.sessionId(),
                          directory.mode() == WorkspaceMode.MANAGED
                              ? directory.environmentId()
                              : null);
                  if (reservation.state() == State.ACCEPTED) {
                    requireVisible(reservation);
                    var branchThread = reservation.threadId();
                    var existing =
                        harness
                            .findThreadState(branchThread)
                            .orElseThrow(() -> DomainException.notFound("thread"));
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
                    return new BranchSource(reservation, grant, directory, null, null, receipt);
                  }

                  var sourceState =
                      harness
                          .findThreadState(source)
                          .orElseThrow(() -> DomainException.notFound("thread"));
                  Long selectedCut =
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
                  TurnPreparation.requireBoundEnvironment(agent, grant.placement());
                  return new BranchSource(
                      reservation, grant, directory, agent, sourceState.headEntryId(), null);
                }));
    if (initial.replay() != null) {
      return initial.replay();
    }
    var reservation = initial.reservation();
    Long branchThread = reservation.threadId();
    boolean hostWriteStarted = false;
    try {
      if (beforePrepare != null) {
        beforePrepare.accept(branchThread);
      }
      creations.requireOwned(reservation);
      AgentRuntime sourceAgent = Objects.requireNonNull(initial.agent());
      Long sessionId = initial.directory().sessionId();
      Long baselineHead = Objects.requireNonNull(initial.sourceHead());
      WorkspaceMode mode = initial.directory().mode();
      boolean stableHead = mode == WorkspaceMode.MANAGED && request.expectedHeadEntryId() != null;
      BranchFiles files;
      if (mode == WorkspaceMode.EXISTING) {
        files = new BranchFiles(initial.directory().cwd(), null, null);
      } else {
        HostStamp stamp = readyHost(initial.directory().environmentId());
        HostWorkspace hostWorkspace = requireHostWorkspace(stamp, reservation);
        Checkout checkout = null;
        if (reservation.recovering()) {
          checkout =
              prepareCheckout(
                  creations, reservation, hostWorkspace, stamp, baselineHead, null, false);
          stableHead = reservation.checkoutIntent().currentFiles();
        } else if (request.turnEndEntryId() != null) {
          String historical =
              workspaceVersions.findCommit(sessionId, request.turnEndEntryId()).orElse(null);
          if (historical != null) {
            try {
              hostWriteStarted = true;
              checkout =
                  prepareCheckout(
                      creations,
                      reservation,
                      hostWorkspace,
                      stamp,
                      baselineHead,
                      historical,
                      false);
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
          creations.requireOwned(reservation);
          hostWriteStarted = true;
          String currentCommit =
              snapshotCurrent(
                  hostWorkspace,
                  new HostWorkspace.Target(stamp, sessionId, source),
                  UUID.randomUUID());
          checkout =
              prepareCheckout(
                  creations, reservation, hostWorkspace, stamp, baselineHead, currentCommit, true);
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
      if (mode == WorkspaceMode.MANAGED && beforePrepare != null) {
        beforePrepare.accept(branchThread);
      }
      creations.requireOwned(reservation);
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
                threadOperations.requireFreeForBranch(source);
                if (reservation.recovering()) {
                  reservation
                      .checkoutIntent()
                      .requireSourceHead(
                          harness
                              .findThreadState(source)
                              .orElseThrow(() -> DomainException.notFound("thread"))
                              .headEntryId());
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
                  beforeAccept.accept(branchThread);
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
                if (mode == WorkspaceMode.MANAGED) {
                  insertManagedThreadWorkspace(
                      jdbc, sessionId, branchThread, files.cwd(), files.initialCommit());
                }
                spaces.directoryChanged(space);
                if (afterAccept != null) {
                  afterAccept.accept(branchThread);
                }
                creations.markAccepted(reservation);
                return receipt;
              }));
    } catch (DomainException failure) {
      if (!hostWriteStarted && !reservation.recovering()) {
        abort(reservation, failure);
      }
      throw failure;
    }
  }

  private void requireStableSource(
      Long actor, Long space, Long source, Long agentId, Long baselineHead) {
    writes.executeWithoutResult(
        status -> {
          authorization.lockStart(actor, source, agentId, space);
          requireSourceHeadAndIdle(source, baselineHead);
        });
  }

  private void requireSourceHeadAndIdle(Long source, Long baselineHead) {
    ThreadState current =
        harness.findThreadState(source).orElseThrow(() -> DomainException.notFound("thread"));
    if (!baselineHead.equals(current.headEntryId())) {
      throw conflict(HarnessConflictReason.TURN_HEAD_CHANGED, "Source Thread head changed");
    }
    if (!isSourceIdleAndSettled(source)) {
      throw conflict(HarnessConflictReason.TURN_BUSY, "Source has active execution or checkpoint");
    }
  }

  private boolean isSourceIdleAndSettled(Long source) {
    return harness.isTreeConverged(source) && !workspaceVersions.isPending(source);
  }

  private static DomainException conflict(HarnessConflictReason reason, String detail) {
    return DomainException.conflict(reason.name(), detail);
  }

  static String branchRequestHash(
      Long actor, Long source, String title, ChatSpaceBranchCreateDTO request) {
    var intent =
        new BranchFingerprint(
            actor,
            source,
            title,
            request.expectedHeadEntryId(),
            request.turnEndEntryId(),
            request.agentId(),
            request.contents(),
            request.useCurrentFiles());
    return sha256(StrictJson.standard().write(intent, "branch creation"));
  }

  static String snapshotCurrent(
      HostWorkspace workspace, HostWorkspace.Target sourceTarget, UUID operationId) {
    String commit = workspace.snapshot(sourceTarget, operationId);
    if (commit == null || !COMMIT_SHA.matcher(commit).matches()) {
      throw EnvironmentHostQueries.unavailable("Workspace snapshot returned an invalid commit");
    }
    return commit;
  }

  HostStamp requireCwd(Long environment, String cwd) {
    return probe.probe(new EnvironmentId(environment), cwd);
  }

  HostStamp readyHost(Long environment) {
    return hostQueries
        .ready(EnvironmentId.of(environment))
        .orElseThrow(
            () -> DomainException.conflict("ENVIRONMENT_OFFLINE", "Environment is offline"));
  }

  HostWorkspace requireHostWorkspace(HostStamp stamp, Reservation reservation) {
    return requireHostWorkspace(hostWorkspaces, stamp, reservation);
  }

  static HostWorkspace requireHostWorkspace(
      ObjectProvider<HostWorkspace> hostWorkspaces, HostStamp stamp, Reservation reservation) {
    HostWorkspace workspace = hostWorkspaces.getIfAvailable();
    // Recovery needs only INSPECT, not another workspace probe or a new write capability.
    if (workspace == null || (!reservation.recovering() && !workspace.available(stamp))) {
      throw EnvironmentHostQueries.unavailable("Managed workspace is not supported by this host");
    }
    return workspace;
  }

  static Checkout prepareCheckout(
      ChatSpaceCreations creations,
      Reservation reservation,
      HostWorkspace workspace,
      HostStamp stamp,
      @Nullable Long sourceHead,
      @Nullable String fromCommit,
      boolean currentFiles) {
    var target = new HostWorkspace.Target(stamp, reservation.sessionId(), reservation.threadId());
    var intent = reservation.checkoutIntent();
    if (intent != null) {
      intent.requireSourceHead(sourceHead);
      if (!stamp.equals(intent.host())) {
        throw EnvironmentHostQueries.stale("Original checkout host is no longer current");
      }
      creations.requireOwned(reservation);
      var observed = inspectCheckout(workspace, target, intent.fromCommit());
      creations.requireOwned(reservation);
      if (observed == null) {
        throw DomainException.conflict("CREATION_IN_PROGRESS", "Creation result is not known yet");
      }
      return observed;
    }

    creations.recordCheckout(
        reservation, new CheckoutIntent(stamp, sourceHead, fromCommit, currentFiles));
    creations.requireOwned(reservation);
    try {
      var checkout =
          fromCommit == null ? workspace.prepare(target) : workspace.fork(target, fromCommit);
      checkoutDirectory(checkout);
      String commit = checkoutCommit(checkout);
      if (fromCommit != null && !fromCommit.equals(commit)) {
        throw EnvironmentHostQueries.unavailable(
            "Workspace preparation returned an unexpected commit");
      }
      return checkout;
    } catch (DomainException failure) {
      if (Thread.currentThread().isInterrupted()
          || (!EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE.equals(failure.reason())
              && !HostWorkspace.WORKSPACE_UNAVAILABLE.equals(failure.reason()))) {
        throw failure;
      }
      creations.requireOwned(reservation);
      Checkout observed;
      try {
        observed = inspectCheckout(workspace, target, fromCommit);
      } catch (DomainException unavailable) {
        failure.addSuppressed(unavailable);
        throw failure;
      }
      creations.requireOwned(reservation);
      if (observed == null) {
        throw failure;
      }
      return observed;
    }
  }

  private static @Nullable Checkout inspectCheckout(
      HostWorkspace workspace, HostWorkspace.Target target, @Nullable String fromCommit) {
    // INSPECT checks the target under the Daemon's session lock. A miss does not fence a late
    // write.
    var observed = workspace.inspect(target);
    if (observed == null
        || observed.unavailableReason() != null
        || observed.directory() == null
        || observed.directory().isBlank()
        || observed.commit() == null
        || !COMMIT_SHA.matcher(observed.commit()).matches()
        || (fromCommit != null && !fromCommit.equals(observed.commit()))) {
      return null;
    }
    return new Checkout(observed.directory(), observed.commit());
  }

  static String checkoutDirectory(Checkout checkout) {
    if (checkout == null || checkout.directory() == null || checkout.directory().isBlank()) {
      throw EnvironmentHostQueries.unavailable("Workspace preparation returned no directory");
    }
    return checkout.directory();
  }

  static String checkoutCommit(Checkout checkout) {
    if (checkout == null
        || checkout.commit() == null
        || !COMMIT_SHA.matcher(checkout.commit()).matches()) {
      throw EnvironmentHostQueries.unavailable("Workspace preparation returned an invalid commit");
    }
    return checkout.commit();
  }

  private static Long qualificationOwner(
      List<SpaceAccess.Qualification> grants, AssetKind kind, Long id) {
    return grants.stream()
        .filter(grant -> grant.asset().kind() == kind && grant.asset().id().equals(id))
        .map(SpaceAccess.Qualification::ownerId)
        .findFirst()
        .orElseThrow(() -> DomainException.notFound("session-assets", "Asset is not available"));
  }

  /** Caller holds the exclusive space guard and all asset qualifications. */
  ChatSpaceSessionCreatedDTO createLocked(
      Long actor,
      Long space,
      @Nullable Long group,
      Long sessionId,
      Long threadId,
      String title,
      WorkspaceMode mode,
      @Nullable String initialCommit,
      TurnIdentity.Placement placement,
      BranchSettings settings,
      @Nullable OpeningTurn opening,
      @Nullable Integer imageLimit) {
    Long targetGroup = ChatSpaceGroups.resolve(jdbc, space, group);
    int position =
        jdbc.sql(
                """
        select coalesce(max(position) + 1, 0) from chat_space_session
        where space_id = :space and group_id = :group
        """)
            .param("space", space)
            .param("group", targetGroup)
            .query(Integer.class)
            .single();
    spaces.directoryChanged(space);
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
              environment_id, cwd, workspace_mode, created_by_user_id)
            values (:space,:group,:position,:session,:environment,:cwd,:mode,:actor)
            """)
                .param("space", space)
                .param("group", targetGroup)
                .param("position", position)
                .param("session", id)
                .param("environment", placement.environmentId())
                .param("cwd", mode == WorkspaceMode.MANAGED ? null : placement.cwd())
                .param("mode", mode.name())
                .param("actor", actor)
                .update(),
        imageLimit,
        space);
    if (mode == WorkspaceMode.MANAGED) {
      insertManagedThreadWorkspace(jdbc, sessionId, threadId, placement.cwd(), initialCommit);
    }
    return new ChatSpaceSessionCreatedDTO(sessionId, threadId);
  }

  static void insertManagedThreadWorkspace(
      JdbcClient jdbc, Long sessionId, Long threadId, String cwd, @Nullable String initialCommit) {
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

  void requireGroup(Long space, @Nullable Long group) {
    ChatSpaceGroups.resolve(jdbc, space, group);
  }

  private void requireVisible(Reservation reservation) {
    if (!jdbc.sql(
            """
        select exists(select 1 from chat_space_session i join chat_space_group g on g.id = i.group_id
        where i.space_id = :space and i.session_id = :session and g.kind <> 'TRASH')
        """)
        .param("space", reservation.spaceId())
        .param("session", reservation.sessionId())
        .query(Boolean.class)
        .single()) {
      throw ChatSpaceService.notFound();
    }
  }

  private void abort(Reservation reservation, DomainException failure) {
    try {
      writes.executeWithoutResult(status -> creations.markAborted(reservation));
    } catch (RuntimeException abortFailure) {
      failure.addSuppressed(abortFailure);
    }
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

  private AgentRuntime resolveAgent(Long agentId, Long agentOwnerId) {
    AgentRuntime agent = agentRuntimes.resolve(agentId, null);
    if (!agent.ownerId().equals(agentOwnerId)) {
      throw DomainException.conflict("ASSET_OWNER_CHANGED", "Agent owner changed");
    }
    return agent;
  }
}
