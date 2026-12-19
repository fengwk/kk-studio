package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDraftDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSchedulePatchDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleRunDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleRunDTO.Result;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleRunPageDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleTargetDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleTargetDTO.Type;
import fun.fengwk.kkstudio.chatspace.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.Names;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioUserLock.Availability;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation.Purpose;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation.Target;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization.Grant;
import fun.fengwk.kkstudio.platform.orchestration.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.orchestration.SessionInitialSettings;
import fun.fengwk.kkstudio.platform.orchestration.SpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations.Role;
import fun.fengwk.kkstudio.work.DurableWorkStore;
import fun.fengwk.kkstudio.work.WorkClaim;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Schedule persistence and dispatch; scheduled input is always submitted as its creator. */
@Service
public class ChatSpaceSchedules {
  static final String WORK_TYPE = "SCHEDULE";
  private static final String CHANGED_TOPIC = "chat_space_changed";

  private record Preparation(
      @Nullable UUID sessionId,
      @Nullable UUID headEntryId,
      Grant grant,
      TurnIdentity.AgentSnapshot agent,
      UUID commandKey,
      Target target,
      TurnPreparation.Selection selection) {}

  private final ChatSpaceScheduleRepository repository;
  private final ChatSpaceService spaces;
  private final SpaceRelations relations;
  private final SpaceAccess access;
  private final HarnessPlacementQuery placements;
  private final HarnessTurnAuthorization authorization;
  private final ChatSpaceSessionCreation sessions;
  private final ObjectProvider<SessionInitialSettings> settings;
  private final ObjectProvider<TurnPreparation> turnPreparation;
  private final ObjectProvider<HarnessRuntime> harness;
  private final ObjectProvider<HarnessCommandAcceptanceOrchestrator> acceptance;
  private final ObjectProvider<ModelImageCountLimitResolver> imageLimits;
  private final DurableWorkStore work;
  private final TransactionTemplate writes;
  private final TransactionTemplate runTransactions;
  private final NotificationBus notifications;

  public ChatSpaceSchedules(
      ChatSpaceScheduleRepository repository,
      ChatSpaceService spaces,
      SpaceRelations relations,
      SpaceAccess access,
      HarnessPlacementQuery placements,
      HarnessTurnAuthorization authorization,
      ChatSpaceSessionCreation sessions,
      ObjectProvider<SessionInitialSettings> settings,
      ObjectProvider<TurnPreparation> turnPreparation,
      ObjectProvider<HarnessRuntime> harness,
      ObjectProvider<HarnessCommandAcceptanceOrchestrator> acceptance,
      ObjectProvider<ModelImageCountLimitResolver> imageLimits,
      JdbcClient jdbc,
      PlatformTransactionManager transactions,
      NotificationBus notifications) {
    this.repository = repository;
    this.spaces = spaces;
    this.relations = relations;
    this.access = access;
    this.placements = placements;
    this.authorization = authorization;
    this.sessions = sessions;
    this.settings = settings;
    this.turnPreparation = turnPreparation;
    this.harness = harness;
    this.acceptance = acceptance;
    this.imageLimits = imageLimits;
    this.notifications = notifications;
    this.work = new DurableWorkStore(WORK_TYPE, jdbc, transactions, notifications);
    this.writes = new TransactionTemplate(transactions);
    this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.runTransactions = new TransactionTemplate(transactions);
    this.runTransactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.runTransactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<ChatSpaceScheduleDTO> list(UUID actor, UUID spaceId) {
    spaces.requireMember(actor, spaceId);
    return repository.list(spaceId);
  }

  @Transactional(readOnly = true)
  public List<Instant> preview(UUID actor, UUID spaceId, ScheduleTriggerDTO trigger, String zone) {
    spaces.requireMember(actor, spaceId);
    return next(trigger, zone, repository.now(), 3);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public ChatSpaceScheduleDTO create(
      UUID actor, UUID spaceId, UUID requestKey, ChatSpaceScheduleDraftDTO draft) {
    validateDraft(draft);
    UUID sessionId = requireTarget(actor, spaceId, draft.agentId(), draft.target());
    UUID id =
        UUID.nameUUIDFromBytes(
            ("chat-space-schedule:" + actor + ":" + spaceId + ":" + requestKey)
                .getBytes(StandardCharsets.UTF_8));
    String hash = Sha256.hex(StrictJson.standard().write(draft, "schedule draft"));
    Optional<String> saved = repository.creationHash(spaceId, id);
    if (saved.isPresent()) {
      if (!saved.get().equals(hash)) {
        throw DomainException.conflict(
            "IDEMPOTENCY_KEY_REUSED", "Schedule creation key already used");
      }
      return repository.find(spaceId, id, false).orElseThrow();
    }
    List<Instant> initialTimes = next(draft.trigger(), draft.timeZone(), repository.now(), 1);
    Instant due = draft.enabled() ? requireNext(initialTimes) : null;
    var result =
        new ChatSpaceScheduleDTO(
            id,
            spaceId,
            title(draft.title()),
            draft.message(),
            draft.enabled(),
            draft.trigger(),
            draft.timeZone(),
            actor,
            draft.agentId(),
            draft.target(),
            due,
            1);
    if (!repository.insert(result, hash, sessionId)) {
      String existingHash =
          repository.creationHash(spaceId, id).orElseThrow(ChatSpaceSchedules::notFound);
      if (!existingHash.equals(hash)) {
        throw DomainException.conflict(
            "IDEMPOTENCY_KEY_REUSED", "Schedule creation key already used");
      }
      return repository.find(spaceId, id, false).orElseThrow(ChatSpaceSchedules::notFound);
    }
    refreshWork(result);
    changed(spaceId);
    return result;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public ChatSpaceScheduleDTO patch(
      UUID actor, UUID spaceId, UUID id, ChatSpaceSchedulePatchDTO patch) {
    if (Boolean.FALSE.equals(patch.enabled())
        && patch.title() == null
        && patch.message() == null
        && patch.trigger() == null
        && patch.timeZone() == null
        && patch.agentId() == null
        && patch.target() == null) {
      spaces.lockMember(actor, spaceId);
      ChatSpaceScheduleDTO locked =
          repository.find(spaceId, id, true).orElseThrow(ChatSpaceSchedules::notFound);
      requireManager(actor, locked);
      requireVersion(locked, ChatSpaceInput.version(patch.expectedVersion()));
      if (locked.enabled()) {
        var paused =
            new ChatSpaceScheduleDTO(
                id,
                spaceId,
                locked.title(),
                locked.message(),
                false,
                locked.trigger(),
                locked.timeZone(),
                locked.ownerUserId(),
                locked.agentId(),
                locked.target(),
                null,
                locked.version() + 1);
        repository.pause(locked);
        refreshWork(paused);
        changed(spaceId);
        return paused;
      }
      return locked;
    }
    spaces.requireMember(actor, spaceId);
    ChatSpaceScheduleDTO snapshot =
        repository.find(spaceId, id, false).orElseThrow(ChatSpaceSchedules::notFound);
    requireOwner(actor, snapshot);
    long expectedVersion = ChatSpaceInput.version(patch.expectedVersion());
    requireVersion(snapshot, expectedVersion);
    UUID agentId = patch.agentId() == null ? snapshot.agentId() : patch.agentId();
    ChatSpaceScheduleTargetDTO target = patch.target() == null ? snapshot.target() : patch.target();

    // Like dispatch, lock membership, assets/shares and any placement before the schedule row.
    UUID targetSessionId = requireTarget(actor, spaceId, agentId, target);
    ChatSpaceScheduleDTO locked =
        repository.find(spaceId, id, true).orElseThrow(ChatSpaceSchedules::notFound);
    requireOwner(actor, locked);
    requireVersion(locked, expectedVersion);
    // A deleted schedule can be recreated with the same ID and initial version.
    if ((patch.agentId() == null && !agentId.equals(locked.agentId()))
        || (patch.target() == null && !target.equals(locked.target()))) {
      throw DomainException.conflict("SCHEDULE_CHANGED", "Schedule target changed before editing");
    }
    String newTitle = patch.title() == null ? locked.title() : title(patch.title());
    String message = patch.message() == null ? locked.message() : patch.message();
    ScheduleTriggerDTO trigger = patch.trigger() == null ? locked.trigger() : patch.trigger();
    String zone = patch.timeZone() == null ? locked.timeZone() : patch.timeZone();
    boolean enabled = patch.enabled() == null ? locked.enabled() : patch.enabled();
    if (message == null || message.isBlank()) {
      throw invalid();
    }
    boolean timingChanged = !trigger.equals(locked.trigger()) || !zone.equals(locked.timeZone());
    List<Instant> nextTimes = next(trigger, zone, repository.now(), 1);
    Instant due;
    if (!enabled) {
      due = null;
    } else if (!timingChanged && locked.enabled() && locked.nextDueAt() != null) {
      due = locked.nextDueAt();
    } else {
      due = requireNext(nextTimes);
    }
    var updated =
        new ChatSpaceScheduleDTO(
            id,
            spaceId,
            newTitle,
            message,
            enabled,
            trigger,
            zone,
            actor,
            agentId,
            target,
            due,
            locked.version() + 1);
    repository.update(updated, targetSessionId);
    refreshWork(updated);
    changed(spaceId);
    return updated;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void delete(UUID actor, UUID spaceId, UUID id, long expectedVersion) {
    spaces.lockMember(actor, spaceId);
    ChatSpaceScheduleDTO locked =
        repository.find(spaceId, id, true).orElseThrow(ChatSpaceSchedules::notFound);
    requireManager(actor, locked);
    requireVersion(locked, expectedVersion);
    work.delete(id);
    repository.delete(spaceId, id);
    changed(spaceId);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ChatSpaceScheduleRunPageDTO runs(UUID actor, UUID spaceId, UUID id, String before) {
    spaces.requireMember(actor, spaceId);
    repository.find(spaceId, id, false).orElseThrow(ChatSpaceSchedules::notFound);
    return repository.runs(id, before);
  }

  public ChatSpaceScheduleRunDTO run(UUID actor, UUID spaceId, UUID id, UUID requestKey) {
    var space = spaces.requireMember(actor, spaceId);
    if (space.archivedAt() != null) {
      throw SpaceAccess.spaceArchived();
    }
    Instant requested = repository.now();
    ChatSpaceScheduleDTO schedule =
        repository.find(spaceId, id, false).orElseThrow(ChatSpaceSchedules::notFound);
    requireOwner(actor, schedule);
    String occurrence = "manual:" + actor + ":" + requestKey;
    Optional<ChatSpaceScheduleRunDTO> replay = repository.findRun(id, occurrence);
    if (replay.isPresent()) {
      return replay.get();
    }
    try {
      return Objects.requireNonNull(
          runOccurrence(schedule, actor, occurrence, requested, TickAction.SUBMIT, null));
    } catch (ScheduleAuthorizationLost lost) {
      handleAuthorizationLoss(schedule, requested, null);
      throw (DomainException) lost.getCause();
    }
  }

  public Optional<WorkClaim> claim() {
    return work.claimNext(UUID.randomUUID(), Duration.ofMinutes(2));
  }

  public void release(WorkClaim claim) {
    work.releasePreservingDue(claim);
  }

  public void dispatch(WorkClaim claim) {
    ChatSpaceScheduleDTO schedule = repository.findById(claim.targetId()).orElse(null);
    if (schedule == null || !schedule.enabled()) {
      finishDispatchClaim(claim, null);
      return;
    }
    var claimedWork = work.find(schedule.id()).orElse(null);
    if (claimedWork == null) {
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
    if (!eligible(schedule, occurrenceAt, false)
        || repository.findRun(schedule.id(), occurrence).isPresent()) {
      finishDispatchClaim(claim, following(schedule, now));
      return;
    }
    try {
      TickAction action = latest == null ? TickAction.RECORD_EXPIRED : TickAction.SUBMIT;
      runOccurrence(schedule, schedule.ownerUserId(), occurrence, occurrenceAt, action, claim);
    } catch (ScheduleAuthorizationLost lost) {
      handleAuthorizationLoss(schedule, occurrenceAt, claim);
    } catch (DomainException failure) {
      if ("SPACE_ARCHIVED".equals(failure.reason())) {
        finishDispatchClaim(claim, following(schedule, repository.now()));
      } else if (isAuthorizationFailure(failure)) {
        handleAuthorizationLoss(schedule, occurrenceAt, claim);
      } else {
        throw failure;
      }
    } catch (TickNoLongerEligible ignored) {
      finishDispatchClaim(claim, following(schedule, repository.now()));
    } catch (StaleClaim ignored) {
      // Configuration changes replace the claimed mailbox; the new wake owns future work.
    }
  }

  private ChatSpaceScheduleRunDTO runOccurrence(
      ChatSpaceScheduleDTO schedule,
      UUID actor,
      String occurrence,
      Instant scheduledAt,
      TickAction action,
      @Nullable WorkClaim claim) {
    if (action == TickAction.RECORD_EXPIRED) {
      ThreadState target = source(schedule.target());
      return Objects.requireNonNull(
          writes.execute(
              status -> {
                lockTarget(
                    actor,
                    schedule.chatSpaceId(),
                    target == null ? null : target.sessionId(),
                    schedule.agentId(),
                    schedule.target(),
                    false);
                requireEligibleTick(schedule, scheduledAt, claim, false);
                ChatSpaceScheduleDTO current =
                    repository
                        .find(schedule.chatSpaceId(), schedule.id(), true)
                        .orElseThrow(ChatSpaceSchedules::notFound);
                if (current.version() != schedule.version()
                    || (claim != null && !current.enabled())) {
                  if (claim != null) {
                    throw new StaleClaim();
                  }
                  return repository.findRun(schedule.id(), occurrence).orElseThrow();
                }
                var record =
                    runRecord(
                        current,
                        actor,
                        occurrence,
                        scheduledAt,
                        null,
                        Result.SKIPPED,
                        "EXPIRED",
                        null);
                repository.insertRun(current.id(), occurrence, record);
                if (claim != null) {
                  work.finishUnchangedClaim(claim, following(current, scheduledAt));
                }
                changed(current.chatSpaceId());
                return record;
              }));
    }
    Preparation initial;
    try {
      initial = prepare(schedule, actor, occurrence, scheduledAt, claim);
    } catch (DomainException rejected) {
      if (isAuthorizationFailure(rejected)) {
        throw new ScheduleAuthorizationLost(rejected);
      }
      if ("SPACE_ARCHIVED".equals(rejected.reason())) {
        throw rejected;
      }
      return recordFailure(schedule, actor, occurrence, scheduledAt, rejected, claim);
    }
    TurnPreparation.Prepared prepared;
    try {
      if (schedule.target().type() == Type.NEW_SESSION) {
        var cwdStamp =
            sessions.requireCwd(schedule.target().environmentId(), schedule.target().cwd());
        prepared = turnPreparation.getObject().prepare(initial.selection(), cwdStamp);
      } else {
        prepared = turnPreparation.getObject().prepare(initial.selection());
      }
    } catch (DomainException rejected) {
      return recordFailure(schedule, actor, occurrence, scheduledAt, rejected, claim);
    }
    try {
      return Objects.requireNonNull(
          runTransactions.execute(
              status -> {
                Grant currentGrant =
                    lockTarget(
                        actor,
                        schedule.chatSpaceId(),
                        initial.sessionId(),
                        schedule.agentId(),
                        schedule.target(),
                        schedule.target().type() == Type.BRANCH);
                requireEligibleTick(schedule, scheduledAt, claim, false);
                ChatSpaceScheduleDTO current =
                    repository
                        .find(schedule.chatSpaceId(), schedule.id(), true)
                        .orElseThrow(ChatSpaceSchedules::notFound);
                Optional<ChatSpaceScheduleRunDTO> existing =
                    repository.findRun(schedule.id(), occurrence);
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
                TurnIdentity.AgentSnapshot currentAgent =
                    settings
                        .getObject()
                        .resolve(current.agentId(), currentGrant.agentOwnerId(), null);
                if (!currentAgent.equals(initial.agent())) {
                  throw DomainException.conflict(
                      "TURN_SELECTION_CHANGED", "Agent configuration changed");
                }
                var currentSelection =
                    turnPreparation
                        .getObject()
                        .select(
                            Purpose.MESSAGE,
                            actor,
                            initial.target(),
                            currentGrant.authorizationSource(),
                            currentGrant.placement(),
                            currentAgent);
                var acceptedAgent = turnPreparation.getObject().freeze(prepared, currentSelection);
                UUID output = submit(actor, current, initial, acceptedAgent, currentGrant);
                Instant after = repository.now();
                Instant next = claim == null ? null : following(current, after);
                var record =
                    runRecord(
                        current,
                        actor,
                        occurrence,
                        scheduledAt,
                        after,
                        Result.SUBMITTED,
                        null,
                        output);
                repository.insertRun(current.id(), occurrence, record);
                if (claim != null) {
                  work.finishUnchangedClaim(claim, next);
                }
                changed(current.chatSpaceId());
                return record;
              }));
    } catch (DomainException rejected) {
      if (isAuthorizationFailure(rejected)) {
        throw new ScheduleAuthorizationLost(rejected);
      }
      if ("SPACE_ARCHIVED".equals(rejected.reason())) {
        throw rejected;
      }
      return recordFailure(schedule, actor, occurrence, scheduledAt, rejected, claim);
    }
  }

  private Preparation prepare(
      ChatSpaceScheduleDTO schedule,
      UUID actor,
      String occurrence,
      Instant scheduledAt,
      @Nullable WorkClaim claim) {
    ThreadState beforePreparation = source(schedule.target());
    UUID sessionId = beforePreparation == null ? null : beforePreparation.sessionId();
    UUID head = beforePreparation == null ? null : beforePreparation.headEntryId();
    return Objects.requireNonNull(
        writes.execute(
            status -> {
              Grant grant =
                  lockTarget(
                      actor,
                      schedule.chatSpaceId(),
                      sessionId,
                      schedule.agentId(),
                      schedule.target(),
                      false);
              requireEligibleTick(schedule, scheduledAt, claim, false);
              ChatSpaceScheduleDTO current =
                  repository
                      .find(schedule.chatSpaceId(), schedule.id(), true)
                      .orElseThrow(ChatSpaceSchedules::notFound);
              requireOwner(actor, current);
              if (current.version() != schedule.version() || !current.enabled() && claim != null) {
                throw DomainException.conflict(
                    "SCHEDULE_CHANGED", "Schedule changed before preparation");
              }
              if (schedule.target().type() == Type.BRANCH
                  && placements.hasPendingInputOrTurn(schedule.target().threadId())) {
                throw DomainException.conflict("TURN_BUSY", "Source has an active turn");
              }
              TurnIdentity.AgentSnapshot agent =
                  settings.getObject().resolve(schedule.agentId(), grant.agentOwnerId(), null);
              UUID key =
                  UUID.nameUUIDFromBytes(
                      (schedule.id() + ":" + occurrence).getBytes(StandardCharsets.UTF_8));
              UUID sessionTarget =
                  schedule.target().type() == Type.NEW_SESSION
                      ? ChatSpaceSessionCreation.id("schedule-session", key.toString())
                      : sessionId;
              UUID threadTarget =
                  schedule.target().type() == Type.BRANCH
                          || schedule.target().type() == Type.NEW_SESSION
                      ? ChatSpaceSessionCreation.id("schedule-thread", key.toString())
                      : schedule.target().threadId();
              var target = new Target(sessionTarget, threadTarget);
              var selection =
                  turnPreparation
                      .getObject()
                      .select(
                          Purpose.MESSAGE,
                          actor,
                          target,
                          grant.authorizationSource(),
                          grant.placement(),
                          agent);
              return new Preparation(sessionId, head, grant, agent, key, target, selection);
            }));
  }

  private Grant lockTarget(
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
            .orElseThrow(ChatSpaceSchedules::notFound);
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
            .orElseThrow(ChatSpaceSchedules::notFound);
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

  private ChatSpaceScheduleRunDTO recordFailure(
      ChatSpaceScheduleDTO schedule,
      UUID actor,
      String occurrence,
      Instant scheduledAt,
      DomainException failure,
      @Nullable WorkClaim claim) {
    String reason = failure.reason() == null ? failure.code().name() : failure.reason();
    boolean busy = "TURN_BUSY".equals(reason);
    String outcomeReason = busy ? "BUSY" : reason;
    return Objects.requireNonNull(
        writes.execute(
            status -> {
              requireEligibleTick(schedule, scheduledAt, claim, true);
              ChatSpaceScheduleDTO current =
                  repository
                      .find(schedule.chatSpaceId(), schedule.id(), true)
                      .orElseThrow(ChatSpaceSchedules::notFound);
              Optional<ChatSpaceScheduleRunDTO> existing =
                  repository.findRun(schedule.id(), occurrence);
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
              Result result = busy ? Result.SKIPPED : Result.NOT_SUBMITTED;
              var record =
                  runRecord(
                      current,
                      actor,
                      occurrence,
                      scheduledAt,
                      started,
                      result,
                      outcomeReason,
                      null);
              repository.insertRun(schedule.id(), occurrence, record);
              if (claim != null) {
                work.finishUnchangedClaim(claim, following(current, scheduledAt));
              }
              changed(schedule.chatSpaceId());
              return record;
            }));
  }

  private enum TickAction {
    SUBMIT,
    RECORD_EXPIRED
  }

  private boolean eligible(ChatSpaceScheduleDTO schedule, Instant occurrence, boolean lock) {
    // Lock accounts before the space, as in turn admission.
    return !accountAvailability(schedule, lock).excludes(occurrence)
        && repository.spaceAccepts(schedule.chatSpaceId(), occurrence, lock);
  }

  private void requireEligibleTick(
      ChatSpaceScheduleDTO schedule, Instant occurrence, @Nullable WorkClaim claim, boolean lock) {
    if (claim != null && !eligible(schedule, occurrence, lock)) {
      throw new TickNoLongerEligible();
    }
  }

  private Availability accountAvailability(ChatSpaceScheduleDTO schedule, boolean lock) {
    UUID environmentId = schedule.target().environmentId();
    if (schedule.target().type() != Type.NEW_SESSION) {
      environmentId =
          harness
              .getObject()
              .findThreadState(schedule.target().threadId())
              .flatMap(state -> relations.placement(ItemKind.SESSION, state.sessionId()))
              .filter(placement -> schedule.chatSpaceId().equals(placement.spaceId()))
              .map(SpaceRelations.Placement::environmentId)
              .orElse(null);
    }
    return access.accountAvailability(
        schedule.ownerUserId(), schedule.agentId(), environmentId, lock);
  }

  private void handleAuthorizationLoss(
      ChatSpaceScheduleDTO expected, Instant occurrence, @Nullable WorkClaim claim) {
    writes.executeWithoutResult(
        status -> {
          if (!eligible(expected, occurrence, true)) {
            if (claim != null) {
              finishDispatchClaim(claim, following(expected, repository.now()));
            }
            return;
          }
          ChatSpaceScheduleDTO current =
              repository.find(expected.chatSpaceId(), expected.id(), true).orElse(null);
          if (current == null
              || current.version() != expected.version()
              || !current.ownerUserId().equals(expected.ownerUserId())
              || !current.enabled()) {
            return;
          }
          repository.pause(current);
          work.delete(current.id());
          changed(current.chatSpaceId());
        });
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

  private @Nullable UUID requireTarget(
      UUID actor, UUID spaceId, UUID agentId, ChatSpaceScheduleTargetDTO target) {
    if (agentId == null || target == null || target.type() == null) {
      throw invalid();
    }
    if (target.type() == Type.NEW_SESSION) {
      String cwd = target.cwd();
      if (target.threadId() != null
          || target.environmentId() == null
          || cwd == null
          || (!DaemonWorkdirSyntax.isAbsolutePath(cwd, DaemonOperatingSystem.LINUX)
              && !DaemonWorkdirSyntax.isAbsolutePath(cwd, DaemonOperatingSystem.WINDOWS))) {
        throw invalid();
      }
    } else if (target.threadId() == null
        || target.environmentId() != null
        || target.cwd() != null
        || target.groupId() != null) {
      throw invalid();
    }
    var source = source(target);
    UUID session = source == null ? null : source.sessionId();
    lockTarget(actor, spaceId, session, agentId, target, false);
    return session;
  }

  private @Nullable ThreadState source(ChatSpaceScheduleTargetDTO target) {
    if (target.type() == Type.NEW_SESSION) {
      return null;
    }
    var state =
        harness
            .getObject()
            .findThreadState(target.threadId())
            .orElseThrow(ChatSpaceSchedules::notFound);
    requireContinueRoot(state, target.threadId());
    return state;
  }

  private UUID submit(
      UUID actor,
      ChatSpaceScheduleDTO schedule,
      Preparation initial,
      TurnIdentity.AgentSnapshot agent,
      Grant grant) {
    UUID key = initial.commandKey();
    var opening =
        new OpeningTurn(
            actor,
            key,
            null,
            AgentMessage.user(schedule.message()),
            agent,
            grant.placement(),
            grant.authorizationSource());
    var target = schedule.target();
    Integer limit = imageLimits.getObject().resolve(agent);
    UUID newThread = initial.target().threadId();
    return switch (target.type()) {
      case CONTINUE -> acceptance
          .getObject()
          .submitTurn(opening.at(target.threadId(), initial.headEntryId()), limit, null)
          .threadId();
      case BRANCH -> {
        boolean replay = harness.getObject().findThreadState(newThread).isPresent();
        var receipt =
            acceptance
                .getObject()
                .createExecutionBranch(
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
        if (placements.hasPendingInputOrTurn(target.threadId())) {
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
              grant.placement(),
              agent.settings(),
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

  private void refreshWork(ChatSpaceScheduleDTO schedule) {
    work.delete(schedule.id());
    if (schedule.enabled() && schedule.nextDueAt() != null) {
      work.requestAt(schedule.id(), schedule.nextDueAt());
    }
  }

  private Instant following(ChatSpaceScheduleDTO schedule, Instant after) {
    return next(schedule.trigger(), schedule.timeZone(), after, 1).stream()
        .findFirst()
        .orElse(null);
  }

  private static ChatSpaceScheduleRunDTO runRecord(
      ChatSpaceScheduleDTO schedule,
      UUID actor,
      String occurrence,
      Instant scheduled,
      @Nullable Instant started,
      Result result,
      @Nullable String reason,
      @Nullable UUID outputThread) {
    return new ChatSpaceScheduleRunDTO(
        UUID.randomUUID(),
        scheduled,
        started,
        schedule.timeZone(),
        actor,
        result,
        reason,
        outputThread);
  }

  private static void validateDraft(ChatSpaceScheduleDraftDTO draft) {
    if (draft == null
        || draft.enabled() == null
        || draft.message() == null
        || draft.message().isBlank()) {
      throw invalid();
    }
    title(draft.title());
    if (draft.agentId() == null || draft.target() == null) {
      throw invalid();
    }
  }

  private static Instant requireNext(List<Instant> times) {
    if (times.isEmpty()) {
      throw invalid();
    }
    return times.getFirst();
  }

  private static String title(String value) {
    if (value == null
        || value.isBlank()
        || value.strip().length() > 256
        || value.chars().anyMatch(Character::isISOControl)) {
      throw invalid();
    }
    try {
      return Names.normalize(value);
    } catch (IllegalArgumentException malformed) {
      throw invalid();
    }
  }

  private static List<Instant> next(
      ScheduleTriggerDTO trigger, String zone, Instant after, int limit) {
    try {
      return ScheduleTiming.next(trigger, zone, after, limit);
    } catch (DateTimeException | IllegalArgumentException error) {
      throw invalid();
    }
  }

  private void requireManager(UUID actor, ChatSpaceScheduleDTO schedule) {
    if (relations
            .membership(schedule.chatSpaceId(), actor)
            .orElseThrow(ChatSpaceSchedules::notFound)
        != Role.OWNER) {
      requireOwner(actor, schedule);
    }
  }

  private static void requireOwner(UUID actor, ChatSpaceScheduleDTO schedule) {
    if (!actor.equals(schedule.ownerUserId())) {
      throw DomainException.forbidden(
          "SCHEDULE_OWNER_REQUIRED", "Only the schedule owner may change it");
    }
  }

  private static void requireVersion(ChatSpaceScheduleDTO schedule, long expected) {
    if (schedule.version() != expected) {
      throw DomainException.versionConflict("schedule", expected, schedule.version());
    }
  }

  private static boolean isAuthorizationFailure(DomainException exception) {
    return exception.code() == DomainErrorCode.NOT_FOUND
        || exception.code() == DomainErrorCode.FORBIDDEN;
  }

  private static DomainException notFound() {
    return DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found");
  }

  private static DomainException invalid() {
    return DomainException.validationReason("INVALID_SCHEDULE", "Invalid schedule configuration");
  }

  private void changed(UUID spaceId) {
    notifications.publish(CHANGED_TOPIC, spaceId.toString());
  }

  private static final class TickNoLongerEligible extends RuntimeException {}

  private static final class StaleClaim extends RuntimeException {
    private StaleClaim() {
      super("schedule claim was superseded");
    }
  }

  private static final class ScheduleAuthorizationLost extends RuntimeException {
    private ScheduleAuthorizationLost(DomainException cause) {
      super(cause);
    }
  }
}
