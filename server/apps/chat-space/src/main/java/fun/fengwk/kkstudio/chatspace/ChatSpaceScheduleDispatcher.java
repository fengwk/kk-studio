package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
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
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.model.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.harness.AgentRuntimeAdapter;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization.Grant;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation.Purpose;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation.Target;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.work.DurableWorkStore;
import fun.fengwk.kkstudio.work.WorkClaim;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Claims due schedules, rechecks authorization and submits their occurrences. */
@Service
public class ChatSpaceScheduleDispatcher {
  private record Preparation(
      @Nullable UUID sessionId,
      @Nullable UUID headEntryId,
      Grant grant,
      AgentRuntime agent,
      UUID commandKey,
      Target target,
      TurnPreparation.Selection selection) {}

  private final ChatSpaceScheduleRepository repository;
  private final ChatSpaceService spaces;
  private final SpaceRelations relations;
  private final SpaceAccess access;
  private final ChatSpaceScheduleTargets targets;
  private final ChatSpaceSessionCreation sessions;
  private final TurnPreparation turnPreparation;
  private final HarnessRuntime harness;
  private final HarnessCommandAcceptanceOrchestrator acceptance;
  private final ModelImageCountLimitResolver imageLimits;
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
      TurnPreparation turnPreparation,
      HarnessRuntime harness,
      HarnessCommandAcceptanceOrchestrator acceptance,
      ModelImageCountLimitResolver imageLimits,
      JdbcClient jdbc,
      PlatformTransactionManager transactions,
      NotificationBus notifications,
      ThreadOperationAdmission threadOperations) {
    this.repository = repository;
    this.spaces = spaces;
    this.relations = relations;
    this.access = access;
    this.targets = targets;
    this.sessions = sessions;
    this.turnPreparation = turnPreparation;
    this.harness = harness;
    this.acceptance = acceptance;
    this.imageLimits = imageLimits;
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
    TurnPreparation.Prepared prepared;
    try {
      if (schedule.target().type() == ScheduleTargetType.NEW_SESSION) {
        var cwdStamp =
            sessions.requireCwd(schedule.target().environmentId(), schedule.target().cwd());
        prepared = turnPreparation.prepare(initial.selection(), cwdStamp);
      } else {
        prepared = turnPreparation.prepare(initial.selection());
      }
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
                    schedule.target().type() == ScheduleTargetType.BRANCH);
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
            if (current.version() != schedule.version()
                || !current.ownerUserId().equals(actor)
                || !currentGrant.equals(initial.grant())) {
              throw DomainException.conflict(
                  "SCHEDULE_CHANGED", "Schedule changed before submission");
            }
            AgentRuntime currentAgent = targets.resolveAgent(current.agentId(), currentGrant);
            if (!currentAgent.equals(initial.agent())) {
              throw DomainException.conflict(
                  "TURN_SELECTION_CHANGED", "Agent configuration changed");
            }
            var currentSelection =
                turnPreparation.select(
                    Purpose.MESSAGE,
                    actor,
                    initial.target(),
                    currentGrant.spaceId(),
                    currentGrant.placement(),
                    currentAgent);
            String preparation = turnPreparation.freeze(prepared, currentSelection);
            if (schedule.target().type() == ScheduleTargetType.BRANCH) {
              threadOperations.requireFreeForBranch(schedule.target().threadId());
            } else if (schedule.target().type() == ScheduleTargetType.CONTINUE) {
              threadOperations.requireFree(schedule.target().threadId());
            }
            UUID output = submit(actor, current, initial, currentAgent, preparation, currentGrant);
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
          Grant grant =
              targets.lockTarget(
                  actor,
                  schedule.chatSpaceId(),
                  sessionId,
                  schedule.agentId(),
                  schedule.target(),
                  false);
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
          if (claim != null
              && !applyTickAction(
                  lockedTargetAction(schedule, scheduledAt, grant, expired),
                  current,
                  occurrence,
                  scheduledAt,
                  claim)) {
            return null;
          }
          if (schedule.target().type() == ScheduleTargetType.BRANCH
              && !harness.isTreeConverged(schedule.target().threadId())) {
            throw DomainException.conflict("TURN_BUSY", "Source has an active turn");
          }
          AgentRuntime agent = targets.resolveAgent(schedule.agentId(), grant);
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
          var selection =
              turnPreparation.select(
                  Purpose.MESSAGE, actor, target, grant.spaceId(), grant.placement(), agent);
          return new Preparation(sessionId, head, grant, agent, key, target, selection);
        });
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
      Grant grant) {
    UUID key = initial.commandKey();
    var opening =
        new OpeningTurn(
            actor,
            key,
            agent.executionOverride(),
            AgentMessage.user(schedule.message()),
            AgentRuntimeAdapter.ref(agent),
            grant.placement(),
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
              WorkspaceMode.EXISTING,
              null,
              grant.placement(),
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
