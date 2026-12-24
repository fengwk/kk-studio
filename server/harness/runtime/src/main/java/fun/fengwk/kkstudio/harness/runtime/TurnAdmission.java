package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Admission, identity and replay for explicit user turns. Platform authorization precedes this
 * lock.
 */
final class TurnAdmission {

  private TurnAdmission() {}

  static TurnReceipt submit(
      HarnessStore.Transaction tx,
      TurnCommand command,
      AcceptancePreflight preflight,
      DriverRegistry drivers) {
    var locked = ThreadTreeLocking.lockTreeAndAncestors(tx, command.threadId(), false, null);
    ThreadState root = locked.threads.get(command.threadId());
    if (root == null) {
      throw DomainException.notFound("thread", "thread does not exist");
    }
    if (!root.id().equals(root.rootThreadId())) {
      throw DomainException.validation("threadId", "turn input requires the execution root");
    }
    var input = new UserMessageCommandPayload(command.message());
    String digest = requestDigest(command, input);
    var existing = tx.commands().findByIdempotencyKey(root.id(), command.idempotencyKey());
    if (existing.isPresent()) {
      var saved = existing.get();
      if (!Objects.equals(saved.submittedBy(), command.actorId())
          || !saved.requestHash().equals(digest)) {
        throw conflict(
            HarnessConflictReason.IDEMPOTENCY_KEY_REUSED,
            "key does not match the accepted request");
      }
      return receipt(tx, root, saved);
    }

    var activity = ExecutionActivity.read(tx, root, drivers);
    TurnIdentity identity;
    UUID appendTo = null;
    boolean clearYolo = false;
    if (command instanceof TurnCommand.Start start) {
      if (!start.expectedHeadEntryId().equals(root.headEntryId())) {
        throw conflict(HarnessConflictReason.TURN_HEAD_CHANGED, "thread head no longer matches");
      }
      if (!activity.converged()
          || tx.threads().listByRoot(root.id()).stream()
              .anyMatch(thread -> ExecutionExitLedger.hasUnconfirmed(tx, thread.id()))) {
        throw conflict(HarnessConflictReason.TURN_BUSY, "execution root is busy");
      }
      identity = freezeStart(tx, root, start, drivers, tx.freezeAuthorizationEpoch());
      clearYolo = root.yoloEnabled() && !start.actorId().equals(root.yoloEnabledBy());
    } else {
      var append = (TurnCommand.Append) command;
      TurnIdentity active = activity.identity();
      if ((activity.status() != ThreadRuntimeStatus.RUNNING
              && activity.status() != ThreadRuntimeStatus.WAITING)
          || active == null
          || !active.turnId().equals(append.turnId())
          || !active.actorId().equals(append.actorId())) {
        throw conflict(
            HarnessConflictReason.TURN_TARGET_INACTIVE, "turn is not active for this actor");
      }
      appendTo = active.turnId();
      identity = active;
    }
    return accept(
        tx, root, command, preflight, input, digest, identity, appendTo, clearYolo, tx.now());
  }

  // The caller inserted the execution root in this transaction and owns its tree lock.
  static TurnReceipt submitFirst(
      HarnessStore.Transaction tx,
      ThreadState root,
      TurnCommand.Start start,
      AcceptancePreflight preflight,
      DriverRegistry drivers,
      long authorizationEpoch) {
    var input = new UserMessageCommandPayload(start.message());
    return accept(
        tx,
        root,
        start,
        preflight,
        input,
        requestDigest(start, input),
        freezeStart(tx, root, start, drivers, authorizationEpoch),
        null,
        false,
        tx.now());
  }

  private static TurnIdentity freezeStart(
      HarnessStore.Transaction tx,
      ThreadState root,
      TurnCommand.Start start,
      DriverRegistry drivers,
      long authorizationEpoch) {
    if (start.modelOverride() != null) {
      drivers.validate(start.modelOverride());
      if (!start.modelOverride().driver().equals(start.agent().driverId())) {
        throw DomainException.validation("execution", "model override does not match Agent driver");
      }
    }
    return new TurnIdentity(
        tx.nextId(),
        start.actorId(),
        start.agent(),
        start.placement(),
        start.authorizationSource(),
        root.headEntryId(),
        authorizationEpoch);
  }

  private static TurnReceipt accept(
      HarnessStore.Transaction tx,
      ThreadState root,
      TurnCommand command,
      AcceptancePreflight preflight,
      UserMessageCommandPayload input,
      String digest,
      TurnIdentity identity,
      UUID appendTo,
      boolean clearYolo,
      Instant now) {
    var session = tx.sessions().find(root.sessionId()).orElseThrow();
    var request = List.of(new NewThreadCommand(input, command.idempotencyKey(), digest));
    var prepared = preflight.prepare(session, request, List.of());
    AcceptCommandsValidation.requirePreflightShape(request, prepared);
    var preparedMessage = (UserMessageCommandPayload) prepared.getFirst().payload();
    String preparationJson =
        command instanceof TurnCommand.Start start ? start.preparationJson() : null;
    BranchSettings settings =
        command instanceof TurnCommand.Start start
            ? new BranchSettings(start.agentId(), start.modelOverride())
            : null;
    var durable =
        new UserMessageCommandPayload(
            preparedMessage.message(), identity, appendTo, settings, preparationJson);
    var accepted =
        new ThreadCommand(
            root.id(),
            root.nextCommandSequence(),
            durable,
            command.idempotencyKey(),
            digest,
            null,
            null,
            null,
            now,
            identity.actorId());
    tx.commands().insert(List.of(accepted));
    tx.threads().update(root.acceptTurnInput(clearYolo, now));
    tx.work().request(new WorkTarget(WorkTargetType.THREAD, root.id()));
    return receipt(tx, root, accepted);
  }

  static Optional<TurnIdentity> acceptedAppendAuthorization(
      HarnessStore.Transaction tx, TurnCommand.Append append) {
    String digest = requestDigest(append, new UserMessageCommandPayload(append.message()));
    return tx.commands()
        .findByIdempotencyKey(append.threadId(), append.idempotencyKey())
        .filter(command -> append.actorId().equals(command.submittedBy()))
        .filter(command -> command.requestHash().equals(digest))
        .map(command -> CommandTurns.identity(tx, command))
        .filter(identity -> append.actorId().equals(identity.actorId()))
        .filter(identity -> append.turnId().equals(identity.turnId()));
  }

  /** Rejects an append whose idempotency key was already used by a different request or actor. */
  static void rejectAppendKeyReuse(HarnessStore.Transaction tx, TurnCommand.Append append) {
    String digest = requestDigest(append, new UserMessageCommandPayload(append.message()));
    tx.commands()
        .findByIdempotencyKey(append.threadId(), append.idempotencyKey())
        .ifPresent(
            saved -> {
              if (!Objects.equals(saved.submittedBy(), append.actorId())
                  || !saved.requestHash().equals(digest)) {
                throw conflict(
                    HarnessConflictReason.IDEMPOTENCY_KEY_REUSED,
                    "key does not match the accepted request");
              }
            });
  }

  static TurnIdentity current(
      HarnessStore.Transaction tx, ThreadState root, DriverRegistry drivers) {
    return ExecutionActivity.read(tx, root, drivers).identity();
  }

  /**
   * Returns the identity used to select a revocation target, including a stopped maintenance turn.
   */
  static TurnIdentity currentForRevocation(
      HarnessStore.Transaction tx, ThreadState root, DriverRegistry drivers) {
    EntryCurrentState state = tx.entries().loadCurrent(root.headEntryId());
    TurnIdentity active = current(tx, root, drivers);
    if (active != null || !root.executionControl().isStopped()) {
      return active;
    }
    Entry openStart = state.openTurnStartEntry();
    if (openStart != null
        && openStart.payload() instanceof TurnStartPayload start
        && start.ownerThreadId().equals(root.id())
        && start.reason() == TurnStartReason.COMPACTION) {
      return start.identity();
    }
    return null;
  }

  static TurnIdentity requireActor(
      HarnessStore.Transaction tx,
      ThreadState root,
      UUID turnId,
      UUID actorId,
      DriverRegistry drivers) {
    TurnIdentity active = current(tx, root, drivers);
    if (active == null || !active.turnId().equals(turnId) || !active.actorId().equals(actorId)) {
      throw conflict(
          HarnessConflictReason.TURN_TARGET_INACTIVE, "turn is not active for this actor");
    }
    return active;
  }

  static TurnReceipt receipt(HarnessStore.Transaction tx, ThreadState root, ThreadCommand command) {
    var identity = CommandTurns.identity(tx, command);
    if (identity == null) {
      throw conflict(
          HarnessConflictReason.IDEMPOTENCY_KEY_REUSED, "key does not match an accepted turn");
    }
    return new TurnReceipt(root.sessionId(), root.id(), command.sequence(), identity.turnId());
  }

  static String requestDigest(TurnCommand command, UserMessageCommandPayload input) {
    var scope = HarnessJson.STRICT_DECIMAL.createArrayNode();
    switch (command) {
      case TurnCommand.Start start -> {
        scope
            .add("START_TURN")
            .add(start.expectedHeadEntryId().toString())
            .add(start.agentId().toString());
        scope.add(HarnessJson.STRICT_DECIMAL.valueToTree(start.modelOverride()));
      }
      case TurnCommand.Append append -> scope.add("APPEND_TO_TURN").add(append.turnId().toString());
    }
    scope.add(ThreadCommandPayloadJsonCodec.requestHash(input));
    return Sha256.hex(scope.toString().getBytes(StandardCharsets.UTF_8));
  }

  private static DomainException conflict(HarnessConflictReason reason, String message) {
    return DomainException.conflict(reason.name(), message);
  }
}
