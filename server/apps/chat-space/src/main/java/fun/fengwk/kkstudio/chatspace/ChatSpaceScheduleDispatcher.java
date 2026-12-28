package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleRunDTO;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleDefinition;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleRun;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleRunOutcome;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTargetType;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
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
import fun.fengwk.kkstudio.work.DurableWorkStore;
import fun.fengwk.kkstudio.work.WorkClaim;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/** Claims due schedules, rechecks authorization and submits their occurrences. */
@Service
public class ChatSpaceScheduleDispatcher {
  private static final Pattern COMMIT_SHA = Pattern.compile("(?:[0-9a-f]{40}|[0-9a-f]{64})");

  private record Preparation(
      @Nullable UUID sessionId,
      @Nullable UUID headEntryId,
      @Nullable Grant grant,
      UUID environmentOwnerId,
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

  private final ChatSpaceScheduleRepository repository;
  private final ChatSpaceService spaces;
  private final SpaceRelations relations;
  private final SpaceAccess access;
  private final ChatSpaceScheduleTargets targets;
  private final ChatSpaceSessionCreation sessions;
  private final ThreadWorkspaces threadWorkspaces;
  private final ObjectProvider<HostWorkspace> hostWorkspaces;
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
  private final NotificationBus notifications;

  public ChatSpaceScheduleDispatcher(
      ChatSpaceScheduleRepository repository,
      ChatSpaceService spaces,
      SpaceRelations relations,
      SpaceAccess access,
      ChatSpaceScheduleTargets targets,
      ChatSpaceSessionCreation sessions,
      ThreadWorkspaces threadWorkspaces,
      ObjectProvider<HostWorkspace> hostWorkspaces,
      WorkspaceVersions workspaceVersions,
      EnvironmentHostQueries hostQueries,
      TurnPreparation turnPreparation,
      HarnessRuntime harness,
      HarnessCommandAcceptanceOrchestrator acceptance,
      ModelImageCountLimitResolver imageLimits,
      JdbcClient jdbc,
      PlatformTransactionManager transactions,
      NotificationBus notifications) {
    this.repository = repository;
    this.spaces = spaces;
    this.relations = relations;
    this.access = access;
    this.targets = targets;
    this.sessions = sessions;
    this.threadWorkspaces = threadWorkspaces;
    this.hostWorkspaces = hostWorkspaces;
    this.workspaceVersions = workspaceVersions;
    this.hostQueries = hostQueries;
    this.turnPreparation = turnPreparation;
    this.harness = harness;
    this.acceptance = acceptance;
    this.imageLimits = imageLimits;
    this.jdbc = jdbc;
    this.notifications = notifications;
    this.work =
        new DurableWorkStore(ChatSpaceScheduleRules.WORK_TYPE, jdbc, transactions, notifications);
    this.writes = new TransactionTemplate(transactions);
    this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.runTransactions = new TransactionTemplate(transactions);
    this.runTransactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.runTransactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  public ChatSpaceScheduleRunDTO run(UUID actor, UUID spaceId, UUID id, UUID requestKey) {
    var space = spaces.requireMember(actor, spaceId);
    if (space.archivedAt() != null) {
      throw SpaceAccess.spaceArchived();
    }
    Instant requested = repository.now();
    ScheduleDefinition schedule =
        repository.find(spaceId, id, false).orElseThrow(ChatSpaceScheduleRules::notFound);
    ChatSpaceScheduleRules.requireOwner(actor, schedule);
    String occurrence = "manual:" + actor + ":" + requestKey;
    Optional<ScheduleRun> replay = repository.findRun(id, occurrence);
    if (replay.isPresent()) {
      return ScheduleMappings.toDto(replay.get());
    }
    return ScheduleMappings.toDto(
        Objects.requireNonNull(runOccurrence(schedule, actor, occurrence, requested, false, null)));
  }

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
          schedule, schedule.ownerUserId(), occurrence, occurrenceAt, latest == null, claim);
    } catch (StaleClaim ignored) {
      // Configuration changes replace the claimed mailbox; the new wake owns future work.
    }
  }

  private @Nullable ScheduleRun runOccurrence(
      ScheduleDefinition schedule,
      UUID actor,
      String occurrence,
      Instant scheduledAt,
      boolean expired,
      @Nullable WorkClaim claim) {
    Preparation initial;
    try {
      initial = prepare(schedule, actor, occurrence, scheduledAt, expired, claim);
    } catch (DomainException rejected) {
      return rejectRun(schedule, actor, occurrence, scheduledAt, expired, rejected, claim);
    }
    if (initial == null) {
      return null;
    }
    PreparedWorkspace workspace;
    try {
      workspace = prepareWorkspace(schedule, actor, initial);
    } catch (DomainException rejected) {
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
                    .find(schedule.chatSpaceId(), schedule.id(), true)
                    .orElseThrow(ChatSpaceScheduleRules::notFound);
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
            boolean managedBranch =
                schedule.target().type() == ScheduleTargetType.BRANCH
                    && initial.mode() == WorkspaceMode.MANAGED;
            if (managedBranch) {
              if (workspaceVersions.isPending(schedule.target().threadId())) {
                throw DomainException.conflict(
                    "WORKSPACE_CHECKPOINT_PENDING", "Workspace checkpoint is still pending");
              }
              ThreadState currentSource =
                  harness
                      .findThreadState(schedule.target().threadId())
                      .orElseThrow(ChatSpaceScheduleRules::notFound);
              if (!Objects.equals(initial.headEntryId(), currentSource.headEntryId())) {
                throw DomainException.conflict(
                    HarnessConflictReason.TURN_HEAD_CHANGED.name(),
                    "Source Thread head changed before submission");
              }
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
            UUID output =
                submit(
                    actor,
                    current,
                    initial,
                    currentAgent,
                    preparation,
                    currentGrant,
                    placement,
                    workspace.initialCommit());
            Instant after = repository.now();
            Instant next = claim == null ? null : following(current, after);
            var record =
                runRecord(actor, scheduledAt, after, ScheduleRunOutcome.SUBMITTED, null, output);
            repository.insertRun(current.id(), occurrence, record);
            if (claim != null) {
              work.finishUnchangedClaim(claim, next);
            }
            ChatSpaceScheduleRules.changed(notifications, current.chatSpaceId());
            return record;
          });
    } catch (DomainException rejected) {
      return rejectRun(schedule, actor, occurrence, scheduledAt, false, rejected, claim);
    }
  }

  private @Nullable Preparation prepare(
      ScheduleDefinition schedule,
      UUID actor,
      String occurrence,
      Instant scheduledAt,
      boolean expired,
      @Nullable WorkClaim claim) {
    ThreadState beforePreparation = targets.source(schedule.target());
    UUID sessionId = beforePreparation == null ? null : beforePreparation.sessionId();
    UUID head = beforePreparation == null ? null : beforePreparation.headEntryId();
    return writes.execute(
        status -> {
          boolean managedNew =
              schedule.target().type() == ScheduleTargetType.NEW_SESSION
                  && schedule.target().workspaceMode() == WorkspaceMode.MANAGED;
          List<Qualification> templateGrants = null;
          Grant grant = null;
          UUID environmentOwnerId;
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
                  .find(schedule.chatSpaceId(), schedule.id(), true)
                  .orElseThrow(ChatSpaceScheduleRules::notFound);
          ChatSpaceScheduleRules.requireOwner(actor, current);
          if (current.version() != schedule.version() || !current.enabled() && claim != null) {
            if (claim != null) {
              throw new StaleClaim();
            }
            throw DomainException.conflict(
                "SCHEDULE_CHANGED", "Schedule changed before preparation");
          }
          if (claim != null) {
            UUID tickEnvironment =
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
          UUID key =
              UUID.nameUUIDFromBytes(
                  (schedule.id() + ":" + occurrence).getBytes(StandardCharsets.UTF_8));
          UUID sessionTarget =
              schedule.target().type() == ScheduleTargetType.NEW_SESSION
                  ? ChatSpaceSessionCreation.id("schedule-session", key.toString())
                  : sessionId;
          UUID threadTarget =
              schedule.target().type() == ScheduleTargetType.BRANCH
                      || schedule.target().type() == ScheduleTargetType.NEW_SESSION
                  ? ChatSpaceSessionCreation.id("schedule-thread", key.toString())
                  : schedule.target().threadId();
          var target = new Target(sessionTarget, threadTarget);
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
          var selection =
              mode == WorkspaceMode.MANAGED
                  ? null
                  : turnPreparation.select(
                      Purpose.MESSAGE, actor, target, grant.spaceId(), grant.placement(), agent);
          return new Preparation(
              sessionId,
              head,
              grant,
              environmentOwnerId,
              agent,
              key,
              target,
              selection,
              mode,
              sourceDirectory);
        });
  }

  /** Resolves or materializes the actual target directory outside database locks. */
  private PreparedWorkspace prepareWorkspace(
      ScheduleDefinition schedule, UUID actor, Preparation initial) {
    var target = schedule.target();
    if (target.type() == ScheduleTargetType.NEW_SESSION) {
      if (target.workspaceMode() == WorkspaceMode.EXISTING) {
        HostStamp cwdStamp = sessions.requireCwd(target.environmentId(), target.cwd());
        return new PreparedWorkspace(
            turnPreparation.prepare(initial.selection(), cwdStamp), null, null, cwdStamp);
      }
      HostStamp stamp = sessions.readyHost(target.environmentId());
      HostWorkspace hostWorkspace = requireHostWorkspace(stamp);
      var checkout =
          hostWorkspace.prepare(
              new HostWorkspace.Target(
                  stamp, initial.target().sessionId(), initial.target().threadId()));
      requireCheckout(checkout);
      var placement =
          new Placement(target.environmentId(), initial.environmentOwnerId(), checkout.directory());
      var selection =
          select(actor, schedule.chatSpaceId(), initial.target(), placement, initial.agent());
      return new PreparedWorkspace(
          turnPreparation.prepare(selection, stamp), placement, checkout.commit(), stamp);
    }
    if (target.type() == ScheduleTargetType.BRANCH
        && initial.mode() == WorkspaceMode.MANAGED
        && initial.sourceDirectory() != null) {
      var source = initial.sourceDirectory();
      UUID sourceThread = target.threadId();
      UUID branchThread = initial.target().threadId();
      UUID baselineHead = Objects.requireNonNull(initial.headEntryId());
      HostStamp stamp = sessions.readyHost(source.environmentId());
      HostWorkspace hostWorkspace = requireHostWorkspace(stamp);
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
            requireSourceHeadAndIdle(sourceThread, baselineHead);
            if (workspaceVersions.isPending(sourceThread)) {
              throw DomainException.conflict(
                  "WORKSPACE_CHECKPOINT_PENDING", "Workspace checkpoint is still pending");
            }
          });
      String snapshot =
          hostWorkspace.snapshot(
              new HostWorkspace.Target(stamp, source.sessionId(), sourceThread),
              initial.commandKey());
      if (snapshot == null || !COMMIT_SHA.matcher(snapshot).matches()) {
        throw DomainException.unavailable(
            EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE,
            "Workspace snapshot returned an invalid commit");
      }
      var checkout =
          hostWorkspace.fork(
              new HostWorkspace.Target(stamp, source.sessionId(), branchThread), snapshot);
      requireCheckout(checkout);
      var branchPlacement =
          new Placement(
              source.environmentId(),
              initial.grant().placement().environmentOwnerId(),
              checkout.directory());
      var selection =
          select(actor, schedule.chatSpaceId(), initial.target(), branchPlacement, initial.agent());
      return new PreparedWorkspace(
          turnPreparation.prepare(selection, stamp), branchPlacement, checkout.commit(), stamp);
    }
    return new PreparedWorkspace(
        turnPreparation.prepare(Objects.requireNonNull(initial.selection())), null, null, null);
  }

  private Selection select(
      UUID actor, UUID spaceId, Target target, Placement placement, AgentRuntime agent) {
    return Objects.requireNonNull(
        writes.execute(
            status ->
                turnPreparation.select(Purpose.MESSAGE, actor, target, spaceId, placement, agent)));
  }

  private void requireSourceHeadAndIdle(UUID source, UUID baselineHead) {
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

  private HostWorkspace requireHostWorkspace(HostStamp stamp) {
    HostWorkspace workspace = hostWorkspaces.getIfAvailable();
    if (workspace == null || !workspace.available(stamp)) {
      throw DomainException.unavailable(
          EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE,
          "Managed workspace is not supported by this host");
    }
    return workspace;
  }

  private static void requireCheckout(HostWorkspace.Checkout checkout) {
    if (checkout == null
        || checkout.directory() == null
        || checkout.directory().isBlank()
        || checkout.commit() == null
        || !COMMIT_SHA.matcher(checkout.commit()).matches()) {
      throw DomainException.unavailable(
          EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE,
          "Workspace preparation was incomplete");
    }
  }

  private @Nullable ScheduleRun recordFailure(
      ScheduleDefinition schedule,
      UUID actor,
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
                  tickAction(acceptsTickWithoutGrant(schedule, scheduledAt), false, false),
                  schedule,
                  occurrence,
                  scheduledAt,
                  claim)) {
            return null;
          }
          ScheduleDefinition current =
              repository
                  .find(schedule.chatSpaceId(), schedule.id(), true)
                  .orElseThrow(ChatSpaceScheduleRules::notFound);
          Optional<ScheduleRun> existing = repository.findRun(schedule.id(), occurrence);
          if (existing.isPresent()) {
            if (claim != null) {
              work.finishUnchangedClaim(claim, following(current, repository.now()));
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
          Instant started = repository.now();
          ScheduleRunOutcome result =
              busy ? ScheduleRunOutcome.SKIPPED : ScheduleRunOutcome.NOT_SUBMITTED;
          var record = runRecord(actor, scheduledAt, started, result, outcomeReason, null);
          repository.insertRun(schedule.id(), occurrence, record);
          if (claim != null) {
            work.finishUnchangedClaim(claim, following(current, scheduledAt));
          }
          ChatSpaceScheduleRules.changed(notifications, schedule.chatSpaceId());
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
    UUID environment = grant.placement().environmentId();
    return tickAction(acceptsTick(schedule, occurrence, environment, false), false, expired);
  }

  private boolean acceptsTickWithoutGrant(ScheduleDefinition schedule, Instant occurrence) {
    UUID environmentId = schedule.target().environmentId();
    if (schedule.target().type() != ScheduleTargetType.NEW_SESSION) {
      environmentId =
          harness
              .findThreadState(schedule.target().threadId())
              .flatMap(state -> relations.placement(state.sessionId()))
              .filter(placement -> schedule.chatSpaceId().equals(placement.spaceId()))
              .map(SpaceRelations.Placement::environmentId)
              .orElse(null);
    }
    // Without a grant (or after rollback), acquire account locks before the space lock.
    return acceptsTick(schedule, occurrence, environmentId, true);
  }

  private boolean acceptsTick(
      ScheduleDefinition schedule, Instant occurrence, @Nullable UUID environment, boolean lock) {
    return !access
            .accountAvailability(schedule.ownerUserId(), schedule.agentId(), environment, lock)
            .excludes(occurrence)
        && repository.spaceAccepts(schedule.chatSpaceId(), occurrence, lock);
  }

  private @Nullable ScheduleRun rejectRun(
      ScheduleDefinition schedule,
      UUID actor,
      String occurrence,
      Instant scheduledAt,
      boolean expired,
      DomainException rejected,
      @Nullable WorkClaim claim) {
    boolean archived = "SPACE_ARCHIVED".equals(rejected.reason());
    boolean authorizationLost = isAuthorizationFailure(rejected);
    if (!archived && !authorizationLost && !expired) {
      return recordFailure(schedule, actor, occurrence, scheduledAt, rejected, claim);
    }
    // A failed lock/submit may have rolled back its transaction. Do not reuse those locks.
    writes.executeWithoutResult(
        status -> {
          var action =
              tickAction(
                  !archived && acceptsTickWithoutGrant(schedule, scheduledAt),
                  authorizationLost,
                  expired);
          if (action == TickAction.RECORD_EXPIRED || action == TickAction.SUBMIT) {
            throw rejected;
          }
          applyTickAction(action, schedule, occurrence, scheduledAt, claim);
        });
    if (claim == null) {
      throw rejected;
    }
    return null;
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
          ChatSpaceScheduleRules.changed(notifications, current.chatSpaceId());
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
        repository.find(expected.chatSpaceId(), expected.id(), true).orElse(null);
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
    ChatSpaceScheduleRules.changed(notifications, current.chatSpaceId());
  }

  private UUID submit(
      UUID actor,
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
            preparation);
    var target = schedule.target();
    Integer limit = imageLimits.resolve(agent.ownerId(), agent.model());
    UUID newThread = initial.target().threadId();
    return switch (target.type()) {
      case CONTINUE -> acceptance
          .submitTurn(opening.at(target.threadId(), initial.headEntryId()), limit, null)
          .threadId();
      case BRANCH -> {
        boolean replay = harness.findThreadState(newThread).isPresent();
        var receipt =
            acceptance.createExecutionBranch(
                target.threadId(),
                initial.headEntryId(),
                null,
                newThread,
                "Scheduled " + key,
                opening,
                limit);
        if (initial.mode() == WorkspaceMode.MANAGED && !replay) {
          ChatSpaceSessionCreation.insertManagedThreadWorkspace(
              jdbc,
              Objects.requireNonNull(initial.sessionId()),
              newThread,
              placement.cwd(),
              Objects.requireNonNull(initialCommit, "initialCommit"));
        }
        if (!replay) {
          spaces.advanceTree(schedule.chatSpaceId());
        }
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
              ChatSpaceSessionCreation.sha256(key.toString()),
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

  private static ScheduleRun runRecord(
      UUID actor,
      Instant scheduled,
      @Nullable Instant started,
      ScheduleRunOutcome result,
      @Nullable String reason,
      @Nullable UUID outputThread) {
    return new ScheduleRun(
        UUID.randomUUID(), scheduled, started, actor, result, reason, outputThread);
  }

  private static boolean isAuthorizationFailure(DomainException exception) {
    return exception.code() == DomainErrorCode.NOT_FOUND
        || exception.code() == DomainErrorCode.FORBIDDEN;
  }

  private static final class StaleClaim extends RuntimeException {
    private StaleClaim() {
      super("schedule claim was superseded");
    }
  }
}
