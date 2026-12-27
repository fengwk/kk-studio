package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDraftDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSchedulePatchDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleRunPageDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleTargetDTO;
import fun.fengwk.kkstudio.chatspace.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.work.DurableWorkStore;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Schedule definition management; scheduled input is always submitted as its creator. */
@Service
public class ChatSpaceSchedules {
  private final ChatSpaceScheduleRepository repository;
  private final ChatSpaceService spaces;
  private final SpaceRelations relations;
  private final ChatSpaceScheduleTargets targets;
  private final DurableWorkStore work;
  private final NotificationBus notifications;

  public ChatSpaceSchedules(
      ChatSpaceScheduleRepository repository,
      ChatSpaceService spaces,
      SpaceRelations relations,
      ChatSpaceScheduleTargets targets,
      JdbcClient jdbc,
      PlatformTransactionManager transactions,
      NotificationBus notifications) {
    this.repository = repository;
    this.spaces = spaces;
    this.relations = relations;
    this.targets = targets;
    this.notifications = notifications;
    this.work =
        new DurableWorkStore(ChatSpaceScheduleRules.WORK_TYPE, jdbc, transactions, notifications);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<ChatSpaceScheduleDTO> list(UUID actor, UUID spaceId) {
    spaces.requireMember(actor, spaceId);
    return repository.list(spaceId);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public ChatSpaceScheduleDTO create(
      UUID actor, UUID spaceId, UUID requestKey, ChatSpaceScheduleDraftDTO draft) {
    validateDraft(draft);
    var previous = repository.creation(actor, spaceId, requestKey);
    if (previous.isPresent() && previous.get().deleted()) {
      spaces.requireMember(actor, spaceId);
      throw deletedSchedule();
    }
    // Search before taking target locks or reserving the key. Replays need no new alarm.
    Instant initialNext =
        previous.isPresent()
            ? null
            : ChatSpaceScheduleRules.next(draft.trigger(), draft.timeZone(), repository.now());
    UUID sessionId = targets.requireTarget(actor, spaceId, draft.agentId(), draft.target());
    UUID id = UUID.randomUUID();
    String hash = Sha256.hex(StrictJson.standard().write(draft, "schedule draft"));
    if (!repository.reserve(actor, spaceId, requestKey, id, hash)) {
      // A separate READ COMMITTED statement sees the winner even after a concurrent insert.
      var saved = repository.creation(actor, spaceId, requestKey).orElseThrow();
      if (saved.deleted()) {
        throw deletedSchedule();
      }
      if (!saved.requestHash().equals(hash)) {
        throw DomainException.conflict(
            "IDEMPOTENCY_KEY_REUSED", "Schedule creation key already used");
      }
      return repository
          .find(spaceId, saved.scheduleId(), false)
          .orElseThrow(ChatSpaceSchedules::deletedSchedule);
    }
    Instant due =
        draft.enabled() ? requireFuture(draft.trigger(), draft.timeZone(), initialNext) : null;
    var result =
        new ChatSpaceScheduleDTO(
            id,
            spaceId,
            ChatSpaceScheduleRules.title(draft.title()),
            draft.message(),
            draft.enabled(),
            draft.trigger(),
            draft.timeZone(),
            actor,
            draft.agentId(),
            draft.target(),
            due,
            1);
    repository.insert(result, sessionId);
    refreshWork(result);
    ChatSpaceScheduleRules.changed(notifications, spaceId);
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
          repository.find(spaceId, id, true).orElseThrow(ChatSpaceScheduleRules::notFound);
      requireManager(actor, locked);
      ChatSpaceScheduleRules.requireVersion(
          locked, ChatSpaceInput.version(patch.expectedVersion()));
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
        ChatSpaceScheduleRules.changed(notifications, spaceId);
        return paused;
      }
      return locked;
    }
    spaces.requireMember(actor, spaceId);
    ChatSpaceScheduleDTO snapshot =
        repository.find(spaceId, id, false).orElseThrow(ChatSpaceScheduleRules::notFound);
    ChatSpaceScheduleRules.requireOwner(actor, snapshot);
    long expectedVersion = ChatSpaceInput.version(patch.expectedVersion());
    ChatSpaceScheduleRules.requireVersion(snapshot, expectedVersion);
    UUID agentId = patch.agentId() == null ? snapshot.agentId() : patch.agentId();
    ChatSpaceScheduleTargetDTO target = patch.target() == null ? snapshot.target() : patch.target();

    ScheduleTriggerDTO trigger = patch.trigger() == null ? snapshot.trigger() : patch.trigger();
    String zone = patch.timeZone() == null ? snapshot.timeZone() : patch.timeZone();
    Instant nextTime = ChatSpaceScheduleRules.next(trigger, zone, repository.now());

    // Like dispatch, lock membership, assets/shares and any placement before the schedule row.
    UUID targetSessionId = targets.requireTarget(actor, spaceId, agentId, target);
    ChatSpaceScheduleDTO locked =
        repository.find(spaceId, id, true).orElseThrow(ChatSpaceScheduleRules::notFound);
    ChatSpaceScheduleRules.requireOwner(actor, locked);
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
    ChatSpaceScheduleRules.changed(notifications, spaceId);
    return updated;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void delete(UUID actor, UUID spaceId, UUID id, long expectedVersion) {
    spaces.lockMember(actor, spaceId);
    ChatSpaceScheduleDTO locked =
        repository.find(spaceId, id, true).orElseThrow(ChatSpaceScheduleRules::notFound);
    requireManager(actor, locked);
    ChatSpaceScheduleRules.requireVersion(locked, expectedVersion);
    work.delete(id);
    repository.delete(spaceId, id);
    ChatSpaceScheduleRules.changed(notifications, spaceId);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ChatSpaceScheduleRunPageDTO runs(UUID actor, UUID spaceId, UUID id, String before) {
    spaces.requireMember(actor, spaceId);
    repository.find(spaceId, id, false).orElseThrow(ChatSpaceScheduleRules::notFound);
    return repository.runs(id, before);
  }

  private static DomainException deletedSchedule() {
    return DomainException.conflict(
        "SCHEDULE_DELETED", "Schedule was deleted; use a new creation key");
  }

  private Instant requireFuture(
      ScheduleTriggerDTO trigger, String zone, @Nullable Instant candidate) {
    // A lock wait may have consumed the precomputed occurrence.
    Instant now = repository.now();
    return ChatSpaceScheduleRules.requireNext(
        candidate != null && !candidate.isAfter(now)
            ? ChatSpaceScheduleRules.next(trigger, zone, now)
            : candidate);
  }

  private void refreshWork(ChatSpaceScheduleDTO schedule) {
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

  private void requireManager(UUID actor, ChatSpaceScheduleDTO schedule) {
    if (relations
            .membership(schedule.chatSpaceId(), actor)
            .orElseThrow(ChatSpaceScheduleRules::notFound)
        != Role.OWNER) {
      ChatSpaceScheduleRules.requireOwner(actor, schedule);
    }
  }
}
