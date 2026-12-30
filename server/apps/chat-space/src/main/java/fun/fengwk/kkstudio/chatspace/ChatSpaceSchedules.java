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
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleDefinition;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleRun;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTarget;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTrigger;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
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
  private final ChatSpaceService spaces;
  private final SpaceRelations relations;
  private final ChatSpaceScheduleTargets targets;
  private final DurableWorkStore work;
  private final NotificationBus notifications;
  private final IdGenerator ids;
  private final HarnessPlacementQuery harness;

  public ChatSpaceSchedules(
      ChatSpaceScheduleRepository repository,
      ChatSpaceService spaces,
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
    this.spaces = spaces;
    this.relations = relations;
    this.targets = targets;
    this.notifications = notifications;
    this.work =
        new DurableWorkStore(ChatSpaceScheduleRules.WORK_TYPE, jdbc, transactions, notifications);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<ChatSpaceScheduleDTO> list(Long actor, Long spaceId) {
    return list(actor, spaceId, null, null);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  List<ChatSpaceScheduleDTO> list(
      Long actor, Long spaceId, @Nullable Long from, @Nullable Integer limit) {
    spaces.requireMember(actor, spaceId);
    return repository.list(spaceId, from, limit).stream().map(ScheduleMappings::toDto).toList();
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ChatSpaceScheduleDTO info(Long actor, Long spaceId, Long id) {
    spaces.requireMember(actor, spaceId);
    return ScheduleMappings.toDto(
        repository.find(spaceId, id, false).orElseThrow(ChatSpaceScheduleRules::notFound));
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public ChatSpaceScheduleDTO create(
      Long actor, Long spaceId, UUID requestKey, ChatSpaceScheduleDraftDTO draft) {
    spaces.requireMember(actor, spaceId);
    validateDraft(draft);
    var previous = repository.creation(actor, spaceId, requestKey);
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
    Long sessionId = targets.requireTarget(actor, spaceId, draft.agentId(), target);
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
      return ScheduleMappings.toDto(
          repository
              .find(spaceId, saved.scheduleId(), false)
              .orElseThrow(ChatSpaceSchedules::deletedSchedule));
    }
    Instant due = draft.enabled() ? requireFuture(trigger, draft.timeZone(), initialNext) : null;
    var result =
        new ScheduleDefinition(
            id,
            spaceId,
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
    repository.insert(result, sessionId);
    refreshWork(result);
    ChatSpaceScheduleRules.changed(notifications, spaceId);
    return ScheduleMappings.toDto(result);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public ChatSpaceScheduleDTO patch(
      Long actor, Long spaceId, Long id, ChatSpaceSchedulePatchDTO patch) {
    if (Boolean.FALSE.equals(patch.enabled())
        && patch.title() == null
        && patch.message() == null
        && patch.trigger() == null
        && patch.timeZone() == null
        && patch.agentId() == null
        && patch.target() == null) {
      spaces.lockMember(actor, spaceId);
      ScheduleDefinition locked =
          repository.find(spaceId, id, true).orElseThrow(ChatSpaceScheduleRules::notFound);
      requireManager(actor, locked);
      ChatSpaceScheduleRules.requireVersion(
          locked, ChatSpaceInput.version(patch.expectedVersion()));
      if (locked.enabled()) {
        var paused =
            new ScheduleDefinition(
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
        return ScheduleMappings.toDto(paused);
      }
      return ScheduleMappings.toDto(locked);
    }
    spaces.requireMember(actor, spaceId);
    ScheduleDefinition snapshot =
        repository.find(spaceId, id, false).orElseThrow(ChatSpaceScheduleRules::notFound);
    ChatSpaceScheduleRules.requireOwner(actor, snapshot);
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

    // Like dispatch, lock membership, assets/shares and any placement before the schedule row.
    Long targetSessionId = targets.requireTarget(actor, spaceId, agentId, target);
    ScheduleDefinition locked =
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
        new ScheduleDefinition(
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
    return ScheduleMappings.toDto(updated);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void delete(Long actor, Long spaceId, Long id, long expectedVersion) {
    spaces.lockMember(actor, spaceId);
    ScheduleDefinition locked =
        repository.find(spaceId, id, true).orElseThrow(ChatSpaceScheduleRules::notFound);
    requireManager(actor, locked);
    ChatSpaceScheduleRules.requireVersion(locked, expectedVersion);
    work.delete(id);
    repository.delete(spaceId, id);
    ChatSpaceScheduleRules.changed(notifications, spaceId);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ChatSpaceScheduleRunPageDTO runs(Long actor, Long spaceId, Long id, String before) {
    spaces.requireMember(actor, spaceId);
    repository.find(spaceId, id, false).orElseThrow(ChatSpaceScheduleRules::notFound);
    var page = repository.runs(id, before);
    return ScheduleMappings.toDto(page, visibleOutputs(actor, spaceId, page.items()));
  }

  private Set<Long> visibleOutputs(Long actor, Long spaceId, List<ScheduleRun> runs) {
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
        .filter(
            root -> {
              var placement = placements.get(root.sessionId());
              return placement != null && spaceId.equals(placement.spaceId());
            })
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

  private void requireManager(Long actor, ScheduleDefinition schedule) {
    if (relations
            .membership(schedule.chatSpaceId(), actor)
            .orElseThrow(ChatSpaceScheduleRules::notFound)
        != Role.OWNER) {
      ChatSpaceScheduleRules.requireOwner(actor, schedule);
    }
  }
}
