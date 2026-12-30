package fun.fengwk.kkstudio.studio;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleDraftDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceSchedulePatchDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleRunPageDTO;
import fun.fengwk.kkstudio.studio.schedule.ScheduleDefinition;
import fun.fengwk.kkstudio.studio.schedule.ScheduleRun;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTarget;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTargetType;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTrigger;
import fun.fengwk.kkstudio.work.DurableWorkStore;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Schedule definition management; scheduled input is always submitted as its creator. */
@Service
public class ChatSpaceSchedules {
  private final ChatSpaceScheduleRepository repository;
  private final SpaceRelations relations;
  private final ChatSpaceScheduleTargets targets;
  private final DurableWorkStore work;
  private final NotificationBus notifications;
  private final IdGenerator ids;
  private final HarnessPlacementQuery harness;

  public ChatSpaceSchedules(
      ChatSpaceScheduleRepository repository,
      SpaceRelations relations,
      ChatSpaceScheduleTargets targets,
      JdbcClient jdbc,
      PlatformTransactionManager transactions,
      NotificationBus notifications,
      IdGenerator ids,
      HarnessPlacementQuery harness) {
    this.ids = ids;
    this.harness = harness;
    this.repository = repository;
    this.relations = relations;
    this.targets = targets;
    this.notifications = notifications;
    this.work =
        new DurableWorkStore(ChatSpaceScheduleRules.WORK_TYPE, jdbc, transactions, notifications);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<ChatSpaceScheduleDTO> list(Long actor) {
    return list(actor, null, null);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  List<ChatSpaceScheduleDTO> list(Long actor, @Nullable Long from, @Nullable Integer limit) {
    return repository.list(actor, from, limit).stream().map(ScheduleMappings::toDto).toList();
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ChatSpaceScheduleDTO info(Long actor, Long id) {
    return ScheduleMappings.toDto(
        repository.find(actor, id, false).orElseThrow(ChatSpaceScheduleRules::notFound));
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public ChatSpaceScheduleDTO create(Long actor, UUID requestKey, ChatSpaceScheduleDraftDTO draft) {
    validateDraft(draft);
    var previous = repository.creation(actor, requestKey);
    if (previous.isPresent() && previous.get().deleted()) {
      throw deletedSchedule();
    }
    ScheduleTrigger trigger = ScheduleMappings.acceptTrigger(draft.trigger());
    ScheduleTarget target = ScheduleMappings.target(draft.target());
    // Search before taking target locks or reserving the key. Replays need no new alarm.
    Instant initialNext =
        previous.isPresent()
            ? null
            : ChatSpaceScheduleRules.next(trigger, draft.timeZone(), repository.now());
    Long id = ids.nextId();
    // Hash the accepted draft so an omitted default and an explicit default are the same request.
    ChatSpaceScheduleDraftDTO accepted =
        new ChatSpaceScheduleDraftDTO(
            draft.title(),
            draft.message(),
            draft.enabled(),
            ScheduleMappings.triggerDto(trigger),
            draft.timeZone(),
            draft.agentId(),
            draft.target());
    String hash = Sha256.hex(StrictJson.standard().write(accepted, "schedule draft"));
    if (!repository.reserve(actor, requestKey, id, hash)) {
      // A separate READ COMMITTED statement sees the winner even after a concurrent insert.
      var saved = repository.creation(actor, requestKey).orElseThrow();
      if (saved.deleted()) {
        throw deletedSchedule();
      }
      if (!saved.requestHash().equals(hash)) {
        throw DomainException.conflict(
            "IDEMPOTENCY_KEY_REUSED", "Schedule creation key already used");
      }
      return ScheduleMappings.toDto(
          repository
              .find(actor, saved.scheduleId(), false)
              .orElseThrow(ChatSpaceSchedules::deletedSchedule));
    }
    var placement = targets.requireTarget(actor, draft.target().spaceId(), draft.agentId(), target);
    Instant due = draft.enabled() ? requireFuture(trigger, draft.timeZone(), initialNext) : null;
    var result =
        new ScheduleDefinition(
            id,
            placement.spaceId(),
            ChatSpaceScheduleRules.title(draft.title()),
            draft.message(),
            draft.enabled(),
            trigger,
            draft.timeZone(),
            actor,
            draft.agentId(),
            target,
            due,
            1);
    repository.insert(result, placement.sessionId());
    refreshWork(result);
    ChatSpaceScheduleRules.changed(notifications, actor);
    return ScheduleMappings.toDto(result);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public ChatSpaceScheduleDTO patch(Long actor, Long id, ChatSpaceSchedulePatchDTO patch) {
    if (Boolean.FALSE.equals(patch.enabled())
        && patch.title() == null
        && patch.message() == null
        && patch.trigger() == null
        && patch.timeZone() == null
        && patch.agentId() == null
        && patch.target() == null) {
      ScheduleDefinition locked =
          repository.find(actor, id, true).orElseThrow(ChatSpaceScheduleRules::notFound);
      ChatSpaceScheduleRules.requireVersion(
          locked, ChatSpaceInput.version(patch.expectedVersion()));
      if (locked.enabled()) {
        var paused =
            new ScheduleDefinition(
                id,
                locked.chatSpaceId(),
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
        ChatSpaceScheduleRules.changed(notifications, actor);
        return ScheduleMappings.toDto(paused);
      }
      return ScheduleMappings.toDto(locked);
    }
    ScheduleDefinition snapshot =
        repository.find(actor, id, false).orElseThrow(ChatSpaceScheduleRules::notFound);
    long expectedVersion = ChatSpaceInput.version(patch.expectedVersion());
    ChatSpaceScheduleRules.requireVersion(snapshot, expectedVersion);
    Long agentId = patch.agentId() == null ? snapshot.agentId() : patch.agentId();
    ScheduleTarget target =
        patch.target() == null ? snapshot.target() : ScheduleMappings.target(patch.target());

    ScheduleTrigger trigger =
        patch.trigger() == null
            ? snapshot.trigger()
            : ScheduleMappings.acceptTrigger(patch.trigger());
    String zone = patch.timeZone() == null ? snapshot.timeZone() : patch.timeZone();
    Instant nextTime = ChatSpaceScheduleRules.next(trigger, zone, repository.now());

    // Like dispatch, lock membership, personal assets and any placement before the schedule row.
    Long requestedSpace =
        patch.target() != null
            ? patch.target().spaceId()
            : target.type() == ScheduleTargetType.NEW_SESSION ? snapshot.chatSpaceId() : null;
    var placement = targets.requireTarget(actor, requestedSpace, agentId, target);
    ScheduleDefinition locked =
        repository.find(actor, id, true).orElseThrow(ChatSpaceScheduleRules::notFound);
    ChatSpaceScheduleRules.requireVersion(locked, expectedVersion);
    String newTitle =
        patch.title() == null ? locked.title() : ChatSpaceScheduleRules.title(patch.title());
    String message = patch.message() == null ? locked.message() : patch.message();
    boolean enabled = patch.enabled() == null ? locked.enabled() : patch.enabled();
    if (message == null || message.isBlank()) {
      throw ChatSpaceScheduleRules.invalid();
    }
    boolean timingChanged = !trigger.equals(locked.trigger()) || !zone.equals(locked.timeZone());
    Instant due;
    if (!enabled) {
      due = null;
    } else if (!timingChanged && locked.enabled() && locked.nextDueAt() != null) {
      due = locked.nextDueAt();
    } else {
      due = requireFuture(trigger, zone, nextTime);
    }
    var updated =
        new ScheduleDefinition(
            id,
            placement.spaceId(),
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
    repository.update(updated, placement.sessionId());
    refreshWork(updated);
    ChatSpaceScheduleRules.changed(notifications, actor);
    return ScheduleMappings.toDto(updated);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void delete(Long actor, Long id, long expectedVersion) {
    deleteLocked(lockForDeletion(actor, id, expectedVersion));
  }

  ScheduleDefinition lockForDeletion(Long actor, Long id, long expectedVersion) {
    ScheduleDefinition locked =
        repository.find(actor, id, true).orElseThrow(ChatSpaceScheduleRules::notFound);
    ChatSpaceScheduleRules.requireVersion(locked, expectedVersion);
    return locked;
  }

  void deleteLocked(ScheduleDefinition locked) {
    work.delete(locked.id());
    repository.delete(locked.id());
    ChatSpaceScheduleRules.changed(notifications, locked.ownerUserId());
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ChatSpaceScheduleRunPageDTO runs(Long actor, Long id, String before) {
    repository.find(actor, id, false).orElseThrow(ChatSpaceScheduleRules::notFound);
    var page = repository.runs(id, before);
    return ScheduleMappings.toDto(page, visibleOutputs(actor, page.items()));
  }

  ChatSpaceScheduleRunPageDTO history(Long actor, Long id, Long from, int limit) {
    repository.find(actor, id, false).orElseThrow(ChatSpaceScheduleRules::notFound);
    var page = repository.history(id, from, limit);
    return ScheduleMappings.toDto(page, visibleOutputs(actor, page.items()));
  }

  private Set<Long> visibleOutputs(Long actor, List<ScheduleRun> runs) {
    var roots =
        harness.threadRoots(
            runs.stream().map(ScheduleRun::outputThreadId).filter(Objects::nonNull).toList());
    if (roots.isEmpty()) {
      return Set.of();
    }
    var placements =
        relations.visiblePlacements(
            actor, roots.stream().map(ThreadRoot::sessionId).distinct().toList());
    return roots.stream()
        .filter(root -> placements.containsKey(root.sessionId()))
        .map(ThreadRoot::threadId)
        .collect(Collectors.toSet());
  }

  private static DomainException deletedSchedule() {
    return DomainException.conflict(
        "SCHEDULE_DELETED", "Schedule was deleted; use a new creation key");
  }

  private Instant requireFuture(ScheduleTrigger trigger, String zone, @Nullable Instant candidate) {
    // A lock wait may have consumed the precomputed occurrence.
    Instant now = repository.now();
    return ChatSpaceScheduleRules.requireNext(
        candidate != null && !candidate.isAfter(now)
            ? ChatSpaceScheduleRules.next(trigger, zone, now)
            : candidate);
  }

  private void refreshWork(ScheduleDefinition schedule) {
    work.delete(schedule.id());
    if (schedule.enabled() && schedule.nextDueAt() != null) {
      work.requestAt(schedule.id(), schedule.nextDueAt());
    }
  }

  private static void validateDraft(ChatSpaceScheduleDraftDTO draft) {
    if (draft == null
        || draft.enabled() == null
        || draft.message() == null
        || draft.message().isBlank()) {
      throw ChatSpaceScheduleRules.invalid();
    }
    ChatSpaceScheduleRules.title(draft.title());
    if (draft.agentId() == null || draft.target() == null) {
      throw ChatSpaceScheduleRules.invalid();
    }
  }
}
