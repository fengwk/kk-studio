package fun.fengwk.kkstudio.workspace;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.work.DurableWorkStore;
import fun.fengwk.kkstudio.work.WorkClaim;
import fun.fengwk.kkstudio.workspace.dto.ScheduleDTO;
import fun.fengwk.kkstudio.workspace.dto.ScheduleDraftDTO;
import fun.fengwk.kkstudio.workspace.dto.SchedulePatchDTO;
import fun.fengwk.kkstudio.workspace.dto.SchedulePreviewDTO;
import fun.fengwk.kkstudio.workspace.dto.SchedulePreviewRequestDTO;
import fun.fengwk.kkstudio.workspace.dto.ScheduleRunDTO;
import fun.fengwk.kkstudio.workspace.dto.ScheduleRunDTO.Result;
import fun.fengwk.kkstudio.workspace.dto.ScheduleRunPageDTO;
import fun.fengwk.kkstudio.workspace.dto.ScheduleTriggerDTO;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class WorkspaceSchedules {
  static final String WORK_TYPE = "SCHEDULE";

  private final ScheduleRepository repository;
  private final StudioUserLock users;
  private final WorkspaceService spaces;
  private final ScheduleTargets targets;
  private final JdbcClient jdbc;
  private final DurableWorkStore work;
  private final TransactionTemplate triggerTransaction;

  private static final class RejectedSubmission extends RuntimeException {
    private final ScheduleDTO schedule;
    private final UUID actorUserId;
    private final String occurrence;
    private final Instant scheduled;
    private final Instant started;
    private final String reason;

    private RejectedSubmission(
        ScheduleDTO schedule,
        UUID actorUserId,
        String occurrence,
        Instant scheduled,
        Instant started,
        DomainException cause) {
      super(cause);
      this.schedule = schedule;
      this.actorUserId = actorUserId;
      this.occurrence = occurrence;
      this.scheduled = scheduled;
      this.started = started;
      this.reason = cause.reason() == null ? cause.code().name() : cause.reason();
    }
  }

  WorkspaceSchedules(
      ScheduleRepository repository,
      StudioUserLock users,
      WorkspaceService spaces,
      ScheduleTargets targets,
      JdbcClient jdbc,
      PlatformTransactionManager transactions,
      NotificationBus notificationBus) {
    this.repository = repository;
    this.users = users;
    this.spaces = spaces;
    this.targets = targets;
    this.jdbc = jdbc;
    this.work = new DurableWorkStore(WORK_TYPE, jdbc, transactions, notificationBus);
    this.triggerTransaction = new TransactionTemplate(transactions);
    this.triggerTransaction.setPropagationBehavior(Propagation.REQUIRES_NEW.value());
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<ScheduleDTO> list(StudioPrincipal actor, UUID space) {
    spaces.get(actor, space);
    return repository.list(space);
  }

  @Transactional(readOnly = true)
  public SchedulePreviewDTO preview(
      StudioPrincipal actor, UUID space, SchedulePreviewRequestDTO request) {
    spaces.get(actor, space);
    return new SchedulePreviewDTO(next(request.trigger(), request.timeZone(), repository.now(), 3));
  }

  @Transactional
  public ScheduleDTO create(StudioPrincipal actor, UUID space, UUID key, ScheduleDraftDTO draft) {
    spaces.lock(actor, space);
    UUID scope = WorkspaceService.derivedId("actor-workspace", actor.userId(), space);
    UUID id = WorkspaceService.derivedId("schedule", scope, key);
    String hash = WorkspacePlacements.fingerprint(draft);
    var existing = repository.creationHash(space, id);
    if (existing.isPresent()) {
      if (!existing.get().equals(hash)) {
        throw DomainException.conflict(
            "IDEMPOTENCY_KEY_REUSED", "Schedule creation key already used");
      }
      return repository.get(space, id, true);
    }
    var schedule = configure(actor, space, id, 1, draft, null);
    repository.insert(space, schedule, hash);
    refreshWork(schedule);
    WorkspaceNotifications.schedules(jdbc, space, id);
    return schedule;
  }

  @Transactional
  public ScheduleDTO patch(StudioPrincipal actor, UUID space, UUID id, SchedulePatchDTO patch) {
    spaces.lock(actor, space);
    var old = repository.get(space, id, true);
    requireVersion(old, WorkspaceInput.version(patch.expectedVersion()));
    boolean changesConfiguration =
        patch.title() != null
            || patch.message() != null
            || patch.trigger() != null
            || patch.timeZone() != null
            || patch.target() != null;
    ScheduleDTO schedule;
    if (Boolean.TRUE.equals(patch.runAsSelf())) {
      if (old.enabled() || changesConfiguration || patch.enabled() != null) {
        throw invalid();
      }
      schedule = paused(old, actor.userId());
    } else if (Boolean.FALSE.equals(patch.enabled()) && !changesConfiguration) {
      schedule = paused(old, old.runAsUserId());
    } else {
      if (!actor.userId().equals(old.runAsUserId())) {
        throw DomainException.forbidden(
            "SCHEDULE_RUN_AS_REQUIRED", "Only the execution account may edit or enable a schedule");
      }
      var draft =
          new ScheduleDraftDTO(
              value(patch.title(), old.title()), value(patch.message(), old.message()),
              value(patch.enabled(), old.enabled()), value(patch.trigger(), old.trigger()),
              value(patch.timeZone(), old.timeZone()), value(patch.target(), old.target()));
      schedule = configure(actor, space, id, old.version() + 1, draft, old);
    }
    repository.update(space, schedule);
    // Replacing the mailbox fences claims acquired under the previous configuration version.
    refreshWork(schedule);
    WorkspaceNotifications.schedules(jdbc, space, id);
    return schedule;
  }

  @Transactional
  public void delete(StudioPrincipal actor, UUID space, UUID id, long expectedVersion) {
    spaces.lock(actor, space);
    requireVersion(repository.get(space, id, true), expectedVersion);
    work.delete(id);
    repository.delete(space, id);
    WorkspaceNotifications.schedules(jdbc, space, id);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ScheduleRunPageDTO runs(StudioPrincipal actor, UUID space, UUID id, String before) {
    spaces.get(actor, space);
    repository.get(space, id, false);
    return repository.runs(space, id, before);
  }

  public ScheduleRunDTO run(StudioPrincipal actor, UUID space, UUID id, UUID key) {
    Instant requested = repository.now();
    String occurrence = "manual:" + actor.userId() + ":" + key;
    try {
      return triggerTransaction.execute(
          status -> {
            spaces.lock(actor, space);
            return trigger(
                actor, space, repository.get(space, id, true), occurrence, requested, false);
          });
    } catch (RejectedSubmission rejected) {
      return triggerTransaction.execute(
          status -> {
            spaces.lock(actor, space);
            repository.get(space, id, true);
            return recordRejection(space, rejected);
          });
    }
  }

  public Optional<WorkClaim> claim() {
    return work.claimNext(UUID.randomUUID(), Duration.ofMinutes(2));
  }

  public void release(WorkClaim claim) {
    work.releasePreservingDue(claim);
  }

  public void auto(WorkClaim claim) {
    try {
      triggerTransaction.executeWithoutResult(status -> auto(claim, null));
    } catch (RejectedSubmission rejected) {
      triggerTransaction.executeWithoutResult(status -> auto(claim, rejected));
    }
  }

  private void auto(WorkClaim claim, RejectedSubmission rejected) {
    UUID id = claim.targetId();
    var identity = repository.executionIdentity(id).orElse(null);
    if (identity == null) {
      return;
    }
    UUID space = identity.workspaceId();
    UUID userId = identity.runAsUserId();
    var access = users.shareAccess(userId);
    spaces.lockWorkspace(space);
    boolean member = spaces.lockMember(space, userId);
    var schedule = repository.find(space, id, true).orElse(null);
    if (schedule == null || !schedule.enabled() || !userId.equals(schedule.runAsUserId())) {
      return;
    }
    var mailbox = work.find(id).orElse(null);
    Instant now = repository.now();
    if (mailbox == null
        || mailbox.availableAt().isAfter(now)
        || mailbox.wakeVersion() != claim.claimedWakeVersion()
        || !claim.leaseToken().equals(mailbox.leaseToken())
        || !mailbox.leaseUntil().isAfter(now)) {
      return;
    }
    if (access == null || !access.enabled() || !member) {
      repository.update(space, paused(schedule, userId));
      work.finishUnchangedClaim(claim, null);
      WorkspaceNotifications.schedules(jdbc, space, id);
      return;
    }
    if (rejected == null) {
      Instant due = mailbox.availableAt();
      var latest =
          ScheduleTiming.previous(schedule.trigger(), schedule.timeZone(), now)
              .filter(at -> !at.isBefore(due));
      Instant occurrence = latest.orElse(due);
      var actor = new StudioPrincipal(userId, "", access.role());
      trigger(actor, space, schedule, "auto:" + occurrence, occurrence, latest.isEmpty());
    } else {
      if (!userId.equals(rejected.actorUserId)
          || schedule.version() != rejected.schedule.version()) {
        return;
      }
      recordRejection(space, rejected);
    }
    // A later minute can become due between the failed submission and its outcome transaction.
    // Keep that occurrence pending instead of advancing it without a submission attempt.
    Instant advanceFrom = rejected == null ? now : rejected.scheduled;
    Instant following =
        next(schedule.trigger(), schedule.timeZone(), advanceFrom, 1).stream()
            .findFirst()
            .orElse(null);
    work.finishUnchangedClaim(claim, following);
  }

  private ScheduleRunDTO trigger(
      StudioPrincipal actor,
      UUID space,
      ScheduleDTO schedule,
      String occurrence,
      Instant scheduled,
      boolean expired) {
    var replay = repository.findRun(space, schedule.id(), occurrence);
    if (replay.isPresent()) {
      return replay.get();
    }
    UUID key =
        UUID.nameUUIDFromBytes((schedule.id() + ":" + occurrence).getBytes(StandardCharsets.UTF_8));
    Instant started = expired ? null : repository.now();
    UUID output = null;
    if (!expired) {
      UUID previous = repository.lastOutput(schedule.id()).orElse(null);
      try {
        output = targets.submit(actor, space, schedule, key, previous);
      } catch (DomainException rejection) {
        // Roll back partial Harness writes and its physical lock ledger before recording failure.
        throw new RejectedSubmission(
            schedule, actor.userId(), occurrence, scheduled, started, rejection);
      }
    }
    String reason = expired ? "EXPIRED" : output == null ? "EXECUTION_NOT_SETTLED" : null;
    var record =
        new ScheduleRunDTO(
            UUID.randomUUID(),
            scheduled,
            started,
            schedule.timeZone(),
            actor.userId(),
            output != null ? Result.SUBMITTED : Result.SKIPPED,
            reason,
            null);
    repository.insertRun(schedule.id(), occurrence, record, output);
    WorkspaceNotifications.schedules(jdbc, space, schedule.id());
    return repository.findRun(space, schedule.id(), occurrence).orElseThrow();
  }

  private ScheduleRunDTO recordRejection(UUID space, RejectedSubmission rejected) {
    var schedule = rejected.schedule;
    var replay = repository.findRun(space, schedule.id(), rejected.occurrence);
    if (replay.isPresent()) {
      return replay.get();
    }
    var record =
        new ScheduleRunDTO(
            UUID.randomUUID(),
            rejected.scheduled,
            rejected.started,
            schedule.timeZone(),
            rejected.actorUserId,
            Result.NOT_SUBMITTED,
            rejected.reason,
            null);
    repository.insertRun(schedule.id(), rejected.occurrence, record, null);
    WorkspaceNotifications.schedules(jdbc, space, schedule.id());
    return record;
  }

  private static ScheduleDTO paused(ScheduleDTO schedule, UUID runAsUserId) {
    return new ScheduleDTO(
        schedule.id(),
        schedule.title(),
        schedule.message(),
        false,
        schedule.trigger(),
        schedule.timeZone(),
        schedule.target(),
        runAsUserId,
        null,
        schedule.version() + 1);
  }

  private ScheduleDTO configure(
      StudioPrincipal actor,
      UUID space,
      UUID id,
      long version,
      ScheduleDraftDTO draft,
      ScheduleDTO old) {
    if (draft.title() == null
        || draft.title().isBlank()
        || draft.title().strip().length() > 256
        || draft.title().chars().anyMatch(Character::isISOControl)
        || draft.message() == null
        || draft.message().isBlank()
        || draft.enabled() == null) {
      throw invalid();
    }
    targets.validate(space, draft.target());
    boolean timingUnchanged =
        old != null
            && old.trigger().equals(draft.trigger())
            && old.timeZone().equals(draft.timeZone());
    Instant due;
    if (timingUnchanged && (!draft.enabled() || old.enabled())) {
      due = draft.enabled() ? old.nextDueAt() : null;
    } else {
      var next = next(draft.trigger(), draft.timeZone(), repository.now(), 1);
      if (next.isEmpty()) {
        throw invalid();
      }
      due = draft.enabled() ? next.getFirst() : null;
    }
    return new ScheduleDTO(
        id,
        draft.title().strip(),
        draft.message(),
        draft.enabled(),
        draft.trigger(),
        draft.timeZone(),
        draft.target(),
        actor.userId(),
        due,
        version);
  }

  private void refreshWork(ScheduleDTO schedule) {
    work.delete(schedule.id());
    if (schedule.nextDueAt() != null) {
      work.requestAt(schedule.id(), schedule.nextDueAt());
    }
  }

  private static void requireVersion(ScheduleDTO schedule, long expected) {
    if (schedule.version() != expected) {
      throw DomainException.versionConflict("schedule", expected, schedule.version());
    }
  }

  private static <T> T value(T value, T previous) {
    return value == null ? previous : value;
  }

  private static List<Instant> next(
      ScheduleTriggerDTO trigger, String zone, Instant now, int limit) {
    try {
      return ScheduleTiming.next(trigger, zone, now, limit);
    } catch (DateTimeException | IllegalArgumentException ex) {
      throw invalid();
    }
  }

  static DomainException invalid() {
    return DomainException.validationReason("INVALID_SCHEDULE", "Invalid schedule configuration");
  }
}
