package fun.fengwk.kkstudio.studio;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity.Placement;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.model.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.harness.AgentRuntimeAdapter;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization.Grant;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Qualification;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation.Prepared;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation.Purpose;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation.Selection;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation.Target;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.studio.ChatSpaceCreations.Kind;
import fun.fengwk.kkstudio.studio.ChatSpaceCreations.Reservation;
import fun.fengwk.kkstudio.studio.ChatSpaceCreations.State;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleRunDTO;
import fun.fengwk.kkstudio.studio.schedule.ScheduleDefinition;
import fun.fengwk.kkstudio.studio.schedule.ScheduleRun;
import fun.fengwk.kkstudio.studio.schedule.ScheduleRunOutcome;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTargetType;
import fun.fengwk.kkstudio.work.DurableWorkStore;
import fun.fengwk.kkstudio.work.WorkClaim;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Claims due schedules, rechecks authorization and submits their occurrences. */
@Service
public class ChatSpaceScheduleDispatcher {

  private record Preflight(@Nullable Preparation preparation, @Nullable ScheduleRun replay) {}

  private record Preparation(
      @Nullable Reservation reservation,
      @Nullable Long sessionId,
      @Nullable Long headEntryId,
      @Nullable Grant grant,
      Long environmentOwnerId,
      AgentRuntime agent,
      UUID commandKey,
      Target target,
      @Nullable Selection selection,
      @Nullable WorkspaceMode mode,
      @Nullable Directory sourceDirectory) {}

  private record PreparedWorkspace(
      Prepared turn,
      @Nullable Placement placement,
      @Nullable String initialCommit,
      @Nullable HostStamp stamp) {}

  private final ChatSpaceCreations creations;
  private final IdGenerator ids;
  private final ChatSpaceScheduleRepository repository;
  private final ChatSpaceService spaces;
  private final SpaceRelations relations;
  private final SpaceAccess access;
  private final ChatSpaceScheduleTargets targets;
  private final ChatSpaceSessionCreation sessions;
  private final ThreadWorkspaces threadWorkspaces;
  private final WorkspaceVersions workspaceVersions;
  private final EnvironmentHostQueries hostQueries;
  private final TurnPreparation turnPreparation;
  private final HarnessRuntime harness;
  private final HarnessCommandAcceptanceOrchestrator acceptance;
  private final ModelImageCountLimitResolver imageLimits;
  private final JdbcClient jdbc;
  private final DurableWorkStore work;
  private final TransactionTemplate writes;
  private final TransactionTemplate runTransactions;
  private final ThreadOperationAdmission threadOperations;
  private final NotificationBus notifications;

  public ChatSpaceScheduleDispatcher(
      ChatSpaceScheduleRepository repository,
      ChatSpaceService spaces,
      SpaceRelations relations,
      SpaceAccess access,
      ChatSpaceScheduleTargets targets,
      ChatSpaceSessionCreation sessions,
      ThreadWorkspaces threadWorkspaces,
      WorkspaceVersions workspaceVersions,
      EnvironmentHostQueries hostQueries,
      TurnPreparation turnPreparation,
      HarnessRuntime harness,
      HarnessCommandAcceptanceOrchestrator acceptance,
      ModelImageCountLimitResolver imageLimits,
      JdbcClient jdbc,
      PlatformTransactionManager transactions,
      NotificationBus notifications,
      ThreadOperationAdmission threadOperations,
      ChatSpaceCreations creations,
      IdGenerator ids) {
    this.creations = creations;
    this.ids = ids;
    this.repository = repository;
    this.spaces = spaces;
    this.relations = relations;
    this.access = access;
    this.targets = targets;
    this.sessions = sessions;
    this.threadWorkspaces = threadWorkspaces;
    this.workspaceVersions = workspaceVersions;
    this.hostQueries = hostQueries;
    this.turnPreparation = turnPreparation;
    this.harness = harness;
    this.acceptance = acceptance;
    this.imageLimits = imageLimits;
    this.jdbc = jdbc;
    this.notifications = notifications;
    this.threadOperations = threadOperations;
    this.work =
        new DurableWorkStore(ChatSpaceScheduleRules.WORK_TYPE, jdbc, transactions, notifications);
    this.writes = new TransactionTemplate(transactions);
    this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.runTransactions = new TransactionTemplate(transactions);
    this.runTransactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.runTransactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  public ChatSpaceScheduleRunDTO run(Long actor, Long id, UUID requestKey) {
    return run(actor, id, requestKey, () -> true);
  }

  ChatSpaceScheduleRunDTO run(Long actor, Long id, UUID requestKey, BooleanSupplier authorized) {
    Instant requested = repository.now();
    ScheduleDefinition schedule =
        repository.find(actor, id, false).orElseThrow(ChatSpaceScheduleRules::notFound);
    if (schedule.chatSpaceId() == null) {
      throw ChatSpaceScheduleRules.invalid();
    }
    String occurrence = "manual:" + actor + ":" + requestKey;
    return ScheduleMappings.toDto(
        Objects.requireNonNull(
            runOccurrence(schedule, actor, occurrence, requested, false, null, authorized)));
  }

  private static void requireAuthorized(BooleanSupplier authorized) {
    if (!authorized.getAsBoolean()) {
      throw new ExecutionDenied();
    }
  }

  static final class ExecutionDenied extends RuntimeException {}

  public Optional<WorkClaim> claim() {
    return work.claimNext(UUID.randomUUID(), Duration.ofMinutes(2));
  }

  public void release(WorkClaim claim) {
    work.releasePreservingDue(claim);
  }

  public void dispatch(WorkClaim claim) {
    ScheduleDefinition schedule = repository.findById(claim.targetId()).orElse(null);
    if (schedule == null || !schedule.enabled()) {
      finishDispatchClaim(claim, null);
      return;
    }
    var claimedWork = work.find(schedule.id()).orElse(null);
    if (claimedWork == null || !claim.leaseToken().equals(claimedWork.leaseToken())) {
      return;
    }
    if (claimedWork.wakeVersion() != claim.claimedWakeVersion()) {
      finishDispatchClaim(claim, null);
      return;
    }
    Instant now = repository.now();
    Instant due = claimedWork.availableAt();
    Instant latest =
        ScheduleTiming.previous(schedule.trigger(), schedule.timeZone(), now)
            .filter(value -> !value.isBefore(due))
            .orElse(null);
    Instant occurrenceAt = latest == null ? due : latest;
    String occurrence = "auto:" + occurrenceAt;
    if (repository.findRun(schedule.id(), occurrence).isPresent()) {
      finishDispatchClaim(claim, following(schedule, now));
      return;
    }
    try {
      runOccurrence(
          schedule,
          schedule.ownerUserId(),
          occurrence,
          occurrenceAt,
          latest == null,
          claim,
          () -> true);
    } catch (StaleClaim ignored) {
      // Configuration changes replace the claimed mailbox; the new wake owns future work.
    }
  }

  private @Nullable ScheduleRun runOccurrence(
      ScheduleDefinition schedule,
      Long actor,
      String occurrence,
      Instant scheduledAt,
      boolean expired,
      @Nullable WorkClaim claim,
      BooleanSupplier authorized) {
    Preparation initial;
    try {
      var preflight = prepare(schedule, actor, occurrence, scheduledAt, expired, claim, authorized);
      if (preflight == null) {
        return null;
      }
      if (preflight.replay() != null) {
        return preflight.replay();
      }
      initial = Objects.requireNonNull(preflight.preparation());
    } catch (ReceiptConflict conflict) {
      if (claim != null) {
        if (!conflict.pendingCheckout) {
          finishDispatchClaim(claim, following(schedule, repository.now()));
        }
        return null;
      }
      throw conflict.failure;
    } catch (DomainException rejected) {
      return rejectRun(schedule, actor, occurrence, scheduledAt, expired, rejected, claim);
    }
    PreparedWorkspace workspace;
    try {
      workspace = prepareWorkspace(schedule, actor, initial);
    } catch (DomainException rejected) {
      abortWithoutCheckout(initial);
      return recordFailure(schedule, actor, occurrence, scheduledAt, rejected, claim);
    }
    try {
      return runTransactions.execute(
          status -> {
            Grant currentGrant =
                targets.lockTarget(
                    actor,
                    schedule.chatSpaceId(),
                    initial.sessionId(),
                    schedule.agentId(),
                    schedule.target(),
                    schedule.target().type() == ScheduleTargetType.BRANCH,
                    workspace.placement() != null
                        ? workspace.placement().cwd()
                        : schedule.target().cwd());
            ScheduleDefinition current =
                repository
                    .find(actor, schedule.id(), true)
                    .orElseThrow(ChatSpaceScheduleRules::notFound);
            if (claim != null) {
              requireClaim(claim);
            }
            if (claim != null
                && !applyTickAction(
                    lockedTargetAction(schedule, scheduledAt, currentGrant, false),
                    current,
                    occurrence,
                    scheduledAt,
                    claim)) {
              return null;
            }
            Optional<ScheduleRun> existing = repository.findRun(schedule.id(), occurrence);
            if (existing.isPresent()) {
              if (claim != null) {
                work.finishUnchangedClaim(claim, following(current, repository.now()));
              } else {
                requireVisible(current, existing.get());
              }
              return existing.get();
            }
            if (claim != null && !current.enabled()) {
              throw new StaleClaim();
            }
            boolean sameGrant =
                initial.grant() != null
                    ? currentGrant.equals(initial.grant())
                    : currentGrant
                        .placement()
                        .environmentOwnerId()
                        .equals(initial.environmentOwnerId());
            if (current.version() != schedule.version()
                || !current.ownerUserId().equals(actor)
                || !sameGrant) {
              throw DomainException.conflict(
                  "SCHEDULE_CHANGED", "Schedule changed before submission");
            }
            AgentRuntime currentAgent = targets.resolveAgent(current.agentId(), currentGrant);
            if (!currentAgent.equals(initial.agent())) {
              throw DomainException.conflict(
                  "TURN_SELECTION_CHANGED", "Agent configuration changed");
            }
            if (initial.sourceDirectory() != null) {
              var currentDirectory =
                  threadWorkspaces
                      .find(schedule.target().threadId())
                      .orElseThrow(ChatSpaceScheduleRules::notFound);
              if (!initial.sourceDirectory().equals(currentDirectory)) {
                throw DomainException.conflict(
                    "TURN_PLACEMENT_CHANGED", "Source workspace changed");
              }
            }
            if (schedule.target().type() == ScheduleTargetType.BRANCH) {
              threadOperations.requireFreeForBranch(schedule.target().threadId());
              requireSourceHeadAndIdle(schedule.target().threadId(), initial.headEntryId());
            } else if (schedule.target().type() == ScheduleTargetType.CONTINUE) {
              threadOperations.requireFree(schedule.target().threadId());
            }
            if (schedule.target().type() == ScheduleTargetType.BRANCH
                && initial.mode() == WorkspaceMode.MANAGED
                && workspaceVersions.isPending(schedule.target().threadId())) {
              throw DomainException.conflict(
                  "WORKSPACE_CHECKPOINT_PENDING", "Workspace checkpoint is still pending");
            }
            Placement placement =
                workspace.placement() == null
                    ? currentGrant.placement()
                    : new Placement(
                        currentGrant.placement().environmentId(),
                        currentGrant.placement().environmentOwnerId(),
                        workspace.placement().cwd());
            if (workspace.stamp() != null) {
              hostQueries.requireCurrent(workspace.stamp());
            }
            var currentSelection =
                turnPreparation.select(
                    Purpose.MESSAGE,
                    actor,
                    initial.target(),
                    currentGrant.spaceId(),
                    placement,
                    currentAgent);
            String preparation = turnPreparation.freeze(workspace.turn(), currentSelection);
            if (initial.reservation() != null) {
              try {
                creations.markAccepted(initial.reservation());
              } catch (DomainException lost) {
                throw new ReceiptConflict(lost, initial.mode() == WorkspaceMode.MANAGED);
              }
            }
            Long output =
                submit(
                    actor,
                    current,
                    initial,
                    currentAgent,
                    preparation,
                    currentGrant,
                    placement,
                    workspace.initialCommit());
            requireAuthorized(authorized);
            Instant after = repository.now();
            Instant next = claim == null ? null : following(current, after);
            var record =
                runRecord(actor, scheduledAt, after, ScheduleRunOutcome.SUBMITTED, null, output);
            repository.insertRun(current.id(), occurrence, record);
            if (claim != null) {
              work.finishUnchangedClaim(claim, next);
            }
            ChatSpaceScheduleRules.changed(notifications, current.ownerUserId());
            return record;
          });
    } catch (ExecutionDenied denied) {
      abortWithoutCheckout(initial);
      throw denied;
    } catch (ReceiptConflict lost) {
      if (claim != null && lost.pendingCheckout) {
        return null;
      }
      throw lost.failure;
    } catch (DomainException rejected) {
      abortWithoutCheckout(initial);
      return rejectRun(schedule, actor, occurrence, scheduledAt, false, rejected, claim);
    }
  }

  private @Nullable Preflight prepare(
      ScheduleDefinition schedule,
      Long actor,
      String occurrence,
      Instant scheduledAt,
      boolean expired,
      @Nullable WorkClaim claim,
      BooleanSupplier authorized) {
    ThreadState beforePreparation = targets.source(schedule.target());
    Long sessionId = beforePreparation == null ? null : beforePreparation.sessionId();
    Long head = beforePreparation == null ? null : beforePreparation.headEntryId();
    return runTransactions.execute(
        status -> {
          boolean managedNew =
              schedule.target().type() == ScheduleTargetType.NEW_SESSION
                  && schedule.target().workspaceMode() == WorkspaceMode.MANAGED;
          List<Qualification> templateGrants = null;
          Grant grant = null;
          Long environmentOwnerId;
          if (managedNew) {
            templateGrants =
                targets.lockManagedTemplate(
                    actor,
                    schedule.chatSpaceId(),
                    schedule.target().environmentId(),
                    schedule.target().groupId(),
                    schedule.agentId());
            environmentOwnerId =
                ChatSpaceScheduleTargets.ownerOf(
                    templateGrants, AssetKind.ENVIRONMENT, schedule.target().environmentId());
          } else {
            grant =
                targets.lockTarget(
                    actor,
                    schedule.chatSpaceId(),
                    sessionId,
                    schedule.agentId(),
                    schedule.target(),
                    false);
            environmentOwnerId = grant.placement().environmentOwnerId();
          }
          ScheduleDefinition current =
              repository
                  .find(actor, schedule.id(), true)
                  .orElseThrow(ChatSpaceScheduleRules::notFound);
          if (current.version() != schedule.version() || !current.enabled() && claim != null) {
            if (claim != null) {
              throw new StaleClaim();
            }
            throw DomainException.conflict(
                "SCHEDULE_CHANGED", "Schedule changed before preparation");
          }
          if (claim != null) {
            requireClaim(claim);
          }
          var existing = repository.findRun(current.id(), occurrence);
          if (existing.isPresent()) {
            if (claim != null) {
              work.finishUnchangedClaim(claim, following(current, repository.now()));
            } else {
              requireVisible(current, existing.get());
            }
            return new Preflight(null, existing.get());
          }
          if (claim != null) {
            Long tickEnvironment =
                grant != null
                    ? grant.placement().environmentId()
                    : schedule.target().environmentId();
            if (!applyTickAction(
                tickAction(
                    acceptsTick(schedule, scheduledAt, tickEnvironment, false), false, expired),
                current,
                occurrence,
                scheduledAt,
                claim)) {
              return null;
            }
          }
          if (schedule.target().type() == ScheduleTargetType.BRANCH
              && !harness.isTreeConverged(schedule.target().threadId())) {
            throw DomainException.conflict("TURN_BUSY", "Source has an active turn");
          }
          AgentRuntime agent =
              grant != null
                  ? targets.resolveAgent(schedule.agentId(), grant)
                  : targets.resolveAgent(
                      schedule.agentId(),
                      ChatSpaceScheduleTargets.ownerOf(
                          templateGrants, AssetKind.AGENT, schedule.agentId()));
          UUID key = occurrenceKey(schedule, occurrence);

          WorkspaceMode mode =
              schedule.target().type() == ScheduleTargetType.NEW_SESSION
                  ? schedule.target().workspaceMode()
                  : null;
          Directory sourceDirectory = null;
          if (schedule.target().type() == ScheduleTargetType.BRANCH) {
            sourceDirectory =
                threadWorkspaces
                    .find(schedule.target().threadId())
                    .orElseThrow(ChatSpaceScheduleRules::notFound);
            mode = sourceDirectory.mode();
            if (mode == WorkspaceMode.MANAGED
                && workspaceVersions.isPending(schedule.target().threadId())) {
              throw DomainException.conflict(
                  "WORKSPACE_CHECKPOINT_PENDING", "Workspace checkpoint is still pending");
            }
          }
          Reservation reservation = null;
          Target target;
          if (current.target().type() == ScheduleTargetType.CONTINUE) {
            target = new Target(sessionId, current.target().threadId());
          } else {
            Long managedEnvironment =
                mode != WorkspaceMode.MANAGED
                    ? null
                    : sourceDirectory == null
                        ? current.target().environmentId()
                        : sourceDirectory.environmentId();
            // Managed preparation is bound to the occurrence's effective schedule revision,
            // including edits that leave the target and message unchanged.
            var intent =
                List.of(
                    occurrence,
                    current.agentId(),
                    current.target(),
                    current.title(),
                    current.message(),
                    managedEnvironment == null ? 0L : current.version());
            String hash = Sha256.hex(StrictJson.standard().write(intent, "schedule occurrence"));
            try {
              reservation =
                  creations.reserve(
                      current.chatSpaceId(),
                      actor,
                      Kind.SCHEDULE,
                      current.id(),
                      key,
                      hash,
                      sessionId,
                      managedEnvironment);
              if (reservation.state() == State.ACCEPTED) {
                // A retained receipt outlives the bounded history; never synthesize a new run.
                throw ChatSpaceScheduleRules.notFound();
              }
            } catch (DomainException failure) {
              throw new ReceiptConflict(
                  failure,
                  "CREATION_IN_PROGRESS".equals(failure.reason())
                      && hasPendingCheckout(current, actor, key));
            }
            target = new Target(reservation.sessionId(), reservation.threadId());
          }
          var selection =
              mode == WorkspaceMode.MANAGED
                  ? null
                  : turnPreparation.select(
                      Purpose.MESSAGE, actor, target, grant.spaceId(), grant.placement(), agent);
          requireAuthorized(authorized);
          return new Preflight(
              new Preparation(
                  reservation,
                  sessionId,
                  head,
                  grant,
                  environmentOwnerId,
                  agent,
                  key,
                  target,
                  selection,
                  mode,
                  sourceDirectory),
              null);
        });
  }

  /** Resolves or materializes the actual target directory outside database locks. */
  private PreparedWorkspace prepareWorkspace(
      ScheduleDefinition schedule, Long actor, Preparation initial) {
    var target = schedule.target();
    if (target.type() == ScheduleTargetType.NEW_SESSION) {
      if (target.workspaceMode() == WorkspaceMode.EXISTING) {
        HostStamp cwdStamp = sessions.requireCwd(target.environmentId(), target.cwd());
        return new PreparedWorkspace(
            turnPreparation.prepare(initial.selection(), cwdStamp), null, null, cwdStamp);
      }
      HostStamp stamp = sessions.readyHost(target.environmentId());
      var reservation = Objects.requireNonNull(initial.reservation());
      HostWorkspace hostWorkspace = sessions.requireHostWorkspace(stamp, reservation);
      var checkout =
          ChatSpaceSessionCreation.prepareCheckout(
              creations, reservation, hostWorkspace, stamp, null, null, false);
      String commit = ChatSpaceSessionCreation.checkoutCommit(checkout);
      var placement =
          new Placement(
              target.environmentId(),
              initial.environmentOwnerId(),
              ChatSpaceSessionCreation.checkoutDirectory(checkout));
      var selection =
          select(actor, schedule.chatSpaceId(), initial.target(), placement, initial.agent());
      creations.requireOwned(reservation);
      return new PreparedWorkspace(
          turnPreparation.prepare(selection, stamp), placement, commit, stamp);
    }
    if (target.type() == ScheduleTargetType.BRANCH
        && initial.mode() == WorkspaceMode.MANAGED
        && initial.sourceDirectory() != null) {
      var source = initial.sourceDirectory();
      Long sourceThread = target.threadId();
      var reservation = Objects.requireNonNull(initial.reservation());
      Long baselineHead = Objects.requireNonNull(initial.headEntryId());
      HostStamp stamp = sessions.readyHost(source.environmentId());
      HostWorkspace hostWorkspace = sessions.requireHostWorkspace(stamp, reservation);
      // Recheck grant, stable head and idle state in a short transaction before host I/O.
      writes.executeWithoutResult(
          status -> {
            targets.lockTarget(
                actor,
                schedule.chatSpaceId(),
                source.sessionId(),
                schedule.agentId(),
                target,
                false);
            threadOperations.requireFree(sourceThread);
            requireSourceHeadAndIdle(sourceThread, baselineHead);
            if (workspaceVersions.isPending(sourceThread)) {
              throw DomainException.conflict(
                  "WORKSPACE_CHECKPOINT_PENDING", "Workspace checkpoint is still pending");
            }
          });
      creations.requireOwned(reservation);
      String snapshot = null;
      if (!reservation.recovering()) {
        snapshot =
            ChatSpaceSessionCreation.snapshotCurrent(
                hostWorkspace,
                new HostWorkspace.Target(stamp, source.sessionId(), sourceThread),
                initial.commandKey());
        // Avoid issuing a checkout for an already obsolete snapshot. Admission still locks the
        // head.
        requireSourceHeadAndIdle(sourceThread, baselineHead);
      }
      var checkout =
          ChatSpaceSessionCreation.prepareCheckout(
              creations, reservation, hostWorkspace, stamp, baselineHead, snapshot, true);
      String commit = ChatSpaceSessionCreation.checkoutCommit(checkout);
      var branchPlacement =
          new Placement(
              source.environmentId(),
              initial.grant().placement().environmentOwnerId(),
              ChatSpaceSessionCreation.checkoutDirectory(checkout));
      var selection =
          select(actor, schedule.chatSpaceId(), initial.target(), branchPlacement, initial.agent());
      creations.requireOwned(reservation);
      return new PreparedWorkspace(
          turnPreparation.prepare(selection, stamp), branchPlacement, commit, stamp);
    }
    return new PreparedWorkspace(
        turnPreparation.prepare(Objects.requireNonNull(initial.selection())), null, null, null);
  }

  private Selection select(
      Long actor, Long spaceId, Target target, Placement placement, AgentRuntime agent) {
    return Objects.requireNonNull(
        writes.execute(
            status ->
                turnPreparation.select(Purpose.MESSAGE, actor, target, spaceId, placement, agent)));
  }

  private void requireSourceHeadAndIdle(Long source, Long baselineHead) {
    ThreadState current =
        harness.findThreadState(source).orElseThrow(() -> DomainException.notFound("thread"));
    if (!baselineHead.equals(current.headEntryId())) {
      throw DomainException.conflict(
          HarnessConflictReason.TURN_HEAD_CHANGED.name(), "Source Thread head changed");
    }
    if (!harness.isTreeConverged(source)) {
      throw DomainException.conflict("TURN_BUSY", "Source has active execution");
    }
  }

  private @Nullable ScheduleRun recordFailure(
      ScheduleDefinition schedule,
      Long actor,
      String occurrence,
      Instant scheduledAt,
      DomainException failure,
      @Nullable WorkClaim claim) {
    String reason = failure.reason() == null ? failure.code().name() : failure.reason();
    boolean busy = "TURN_BUSY".equals(reason);
    String outcomeReason = busy ? "BUSY" : reason;
    return writes.execute(
        status -> {
          if (claim != null
              && !applyTickAction(
                  tickAction(
                      acceptsTick(schedule, scheduledAt, currentEnvironment(schedule), true),
                      false,
                      false),
                  schedule,
                  occurrence,
                  scheduledAt,
                  claim)) {
            return null;
          }
          ScheduleDefinition current =
              repository
                  .find(actor, schedule.id(), true)
                  .orElseThrow(ChatSpaceScheduleRules::notFound);
          Optional<ScheduleRun> existing = repository.findRun(schedule.id(), occurrence);
          if (existing.isPresent()) {
            if (claim != null) {
              work.finishUnchangedClaim(claim, following(current, repository.now()));
            } else {
              throw failure;
            }
            return existing.get();
          }
          if (current.version() != schedule.version()
              || !current.ownerUserId().equals(actor)
              || (claim != null && !current.enabled())) {
            if (claim != null) {
              throw new StaleClaim();
            }
            throw DomainException.conflict(
                "SCHEDULE_CHANGED", "Schedule changed before run result was recorded");
          }
          // Do not turn unknown host work into an occurrence result. For automatic dispatch,
          // leave the claim to expire so only a still-eligible occurrence can reconcile it.
          if (hasPendingCheckout(current, actor, occurrenceKey(current, occurrence))) {
            if (claim != null) {
              return null;
            }
            throw failure;
          }
          Instant started = repository.now();
          ScheduleRunOutcome result =
              busy ? ScheduleRunOutcome.SKIPPED : ScheduleRunOutcome.NOT_SUBMITTED;
          var record = runRecord(actor, scheduledAt, started, result, outcomeReason, null);
          repository.insertRun(schedule.id(), occurrence, record);
          if (claim != null) {
            work.finishUnchangedClaim(claim, following(current, scheduledAt));
          }
          ChatSpaceScheduleRules.changed(notifications, schedule.ownerUserId());
          return record;
        });
  }

  enum TickAction {
    SUBMIT,
    SKIP_OCCURRENCE,
    DISABLE,
    RECORD_EXPIRED
  }

  static TickAction tickAction(boolean acceptsTick, boolean authorizationLost, boolean expired) {
    if (!acceptsTick) {
      return TickAction.SKIP_OCCURRENCE;
    }
    if (authorizationLost) {
      return TickAction.DISABLE;
    }
    return expired ? TickAction.RECORD_EXPIRED : TickAction.SUBMIT;
  }

  private TickAction lockedTargetAction(
      ScheduleDefinition schedule, Instant occurrence, Grant grant, boolean expired) {
    // lockTarget already holds the participating accounts and space. Reuse the locked
    // placement and only read their recovery times, without taking qualification locks again.
    Long environment = grant.placement().environmentId();
    return tickAction(acceptsTick(schedule, occurrence, environment, false), false, expired);
  }

  private @Nullable Long currentEnvironment(ScheduleDefinition schedule) {
    Long environmentId = schedule.target().environmentId();
    if (schedule.target().type() != ScheduleTargetType.NEW_SESSION) {
      environmentId =
          harness
              .findThreadState(schedule.target().threadId())
              .flatMap(state -> relations.placement(state.sessionId()))
              .filter(placement -> schedule.chatSpaceId().equals(placement.spaceId()))
              .map(SpaceRelations.Placement::environmentId)
              .orElse(null);
    }
    return environmentId;
  }

  private boolean acceptsTick(
      ScheduleDefinition schedule, Instant occurrence, @Nullable Long environment, boolean lock) {
    return !access
        .accountAvailability(schedule.ownerUserId(), schedule.agentId(), environment, lock)
        .excludes(occurrence);
  }

  private @Nullable ScheduleRun rejectRun(
      ScheduleDefinition schedule,
      Long actor,
      String occurrence,
      Instant scheduledAt,
      boolean expired,
      DomainException rejected,
      @Nullable WorkClaim claim) {
    boolean authorizationLost = isAuthorizationFailure(rejected);
    if (!authorizationLost && !expired) {
      return recordFailure(schedule, actor, occurrence, scheduledAt, rejected, claim);
    }
    // A failed lock/submit may have rolled back its transaction. Do not reuse those locks.
    var result =
        writes.execute(
            status -> {
              Long environment = currentEnvironment(schedule);
              boolean accepts = acceptsTick(schedule, scheduledAt, environment, true);
              boolean lost =
                  accepts
                      && authorizationLost
                      && !targets.stillAuthorized(
                          actor, schedule.chatSpaceId(), schedule.agentId(), environment);
              var action = tickAction(accepts, lost, expired);
              if (action == TickAction.SUBMIT && claim != null) {
                return recordFailure(schedule, actor, occurrence, scheduledAt, rejected, claim);
              }
              if (action == TickAction.RECORD_EXPIRED || action == TickAction.SUBMIT) {
                throw rejected;
              }
              applyTickAction(action, schedule, occurrence, scheduledAt, claim);
              return null;
            });
    if (claim == null) {
      throw rejected;
    }
    return result;
  }

  private boolean applyTickAction(
      TickAction action,
      ScheduleDefinition current,
      String occurrence,
      Instant scheduledAt,
      @Nullable WorkClaim claim) {
    switch (action) {
      case SUBMIT -> {
        return true;
      }
      case SKIP_OCCURRENCE -> {
        if (claim != null) {
          finishDispatchClaim(claim, following(current, repository.now()));
        }
      }
      case DISABLE -> disableAfterAuthorizationLoss(current, claim);
      case RECORD_EXPIRED -> {
        if (repository.findRun(current.id(), occurrence).isEmpty()) {
          var record =
              runRecord(
                  current.ownerUserId(),
                  scheduledAt,
                  null,
                  ScheduleRunOutcome.SKIPPED,
                  "EXPIRED",
                  null);
          repository.insertRun(current.id(), occurrence, record);
          ChatSpaceScheduleRules.changed(notifications, current.ownerUserId());
        }
        work.finishUnchangedClaim(
            Objects.requireNonNull(claim), following(current, repository.now()));
      }
    }
    return false;
  }

  private void disableAfterAuthorizationLoss(
      ScheduleDefinition expected, @Nullable WorkClaim claim) {
    ScheduleDefinition current =
        repository.find(expected.ownerUserId(), expected.id(), true).orElse(null);
    if (current == null
        || current.version() != expected.version()
        || !current.ownerUserId().equals(expected.ownerUserId())
        || !current.enabled()) {
      return;
    }
    if (claim != null
        && work.lockClaimed(claim)
            .filter(row -> row.wakeVersion() == claim.claimedWakeVersion())
            .isEmpty()) {
      return;
    }
    repository.pause(current);
    work.delete(current.id());
    ChatSpaceScheduleRules.changed(notifications, current.ownerUserId());
  }

  private Long submit(
      Long actor,
      ScheduleDefinition schedule,
      Preparation initial,
      AgentRuntime agent,
      String preparation,
      Grant grant,
      Placement placement,
      @Nullable String initialCommit) {
    UUID key = initial.commandKey();
    var opening =
        new OpeningTurn(
            actor,
            key,
            agent.executionOverride(),
            AgentMessage.user(schedule.message()),
            AgentRuntimeAdapter.ref(agent),
            placement,
            grant.spaceId(),
            preparation,
            CommandKeyKind.SCHEDULE);
    var target = schedule.target();
    Integer limit = imageLimits.resolve(agent.ownerId(), agent.model());
    Long newThread = initial.target().threadId();
    return switch (target.type()) {
      case CONTINUE -> acceptance
          .submitTurn(opening.at(target.threadId(), initial.headEntryId()), limit, null)
          .threadId();
      case BRANCH -> {
        var receipt =
            acceptance.createExecutionBranch(
                target.threadId(),
                initial.headEntryId(),
                null,
                newThread,
                "Scheduled " + key,
                opening,
                limit);
        if (initial.mode() == WorkspaceMode.MANAGED) {
          ChatSpaceSessionCreation.insertManagedThreadWorkspace(
              jdbc,
              Objects.requireNonNull(initial.sessionId()),
              newThread,
              placement.cwd(),
              Objects.requireNonNull(initialCommit, "initialCommit"));
        }
        spaces.directoryChanged(schedule.chatSpaceId());
        // Branch admission still holds the source row lock. Pending input can leave head unchanged.
        if (!harness.isTreeConverged(target.threadId())) {
          throw DomainException.conflict("TURN_BUSY", "Source has pending execution");
        }
        yield receipt.threadId();
      }
      case NEW_SESSION -> sessions
          .createLocked(
              actor,
              schedule.chatSpaceId(),
              target.groupId(),
              initial.target().sessionId(),
              newThread,
              schedule.title(),
              target.workspaceMode(),
              initialCommit,
              placement,
              new BranchSettings(agent.agentId(), agent.executionOverride()),
              opening,
              limit)
          .threadId();
    };
  }

  private void finishDispatchClaim(WorkClaim claim, @Nullable Instant following) {
    writes.executeWithoutResult(
        status -> {
          var current = work.lockClaimed(claim);
          if (current.isEmpty()) {
            return;
          }
          if (current.get().wakeVersion() != claim.claimedWakeVersion()) {
            work.complete(claim);
          } else {
            work.finishUnchangedClaim(claim, following);
          }
        });
  }

  private Instant following(ScheduleDefinition schedule, Instant after) {
    return ChatSpaceScheduleRules.next(schedule.trigger(), schedule.timeZone(), after);
  }

  private ScheduleRun runRecord(
      Long actor,
      Instant scheduled,
      @Nullable Instant started,
      ScheduleRunOutcome result,
      @Nullable String reason,
      @Nullable Long outputThread) {
    return new ScheduleRun(ids.nextId(), scheduled, started, actor, result, reason, outputThread);
  }

  private static boolean isAuthorizationFailure(DomainException exception) {
    return exception.code() == DomainErrorCode.NOT_FOUND
        || exception.code() == DomainErrorCode.FORBIDDEN;
  }

  private void abortWithoutCheckout(Preparation initial) {
    // A managed checkout may already exist; leave its receipt pending reconciliation.
    if (initial.reservation() != null && initial.mode() == WorkspaceMode.EXISTING) {
      runTransactions.executeWithoutResult(status -> creations.markAborted(initial.reservation()));
    }
  }

  private void requireVisible(ScheduleDefinition schedule, ScheduleRun run) {
    if (run.outputThreadId() != null
        && harness
            .findThreadState(run.outputThreadId())
            .flatMap(state -> relations.lockPlacement(schedule.chatSpaceId(), state.sessionId()))
            .filter(
                placement ->
                    access.canUseEnv(
                        schedule.ownerUserId(), placement.environmentId(), schedule.chatSpaceId()))
            .isEmpty()) {
      throw new ReceiptConflict(ChatSpaceScheduleRules.notFound(), false);
    }
  }

  private void requireClaim(WorkClaim claim) {
    if (work.lockClaimed(claim)
        .filter(row -> row.wakeVersion() == claim.claimedWakeVersion())
        .isEmpty()) {
      throw new StaleClaim();
    }
  }

  private static UUID occurrenceKey(ScheduleDefinition schedule, String occurrence) {
    return UUID.nameUUIDFromBytes(
        (schedule.id() + ":" + occurrence).getBytes(StandardCharsets.UTF_8));
  }

  private boolean hasPendingCheckout(ScheduleDefinition schedule, Long actor, UUID key) {
    var reservation =
        creations.find(schedule.chatSpaceId(), actor, Kind.SCHEDULE, schedule.id(), key);
    return reservation != null && reservation.checkoutIntent() != null;
  }

  // A competing reservation or lost lease must not write a failure over the owner's result.
  private static final class ReceiptConflict extends RuntimeException {
    private final DomainException failure;

    private final boolean pendingCheckout;

    private ReceiptConflict(DomainException failure, boolean pendingCheckout) {
      super(failure);
      this.failure = failure;
      this.pendingCheckout = pendingCheckout;
    }
  }

  private static final class StaleClaim extends RuntimeException {
    private StaleClaim() {
      super("schedule claim was superseded");
    }
  }
}
