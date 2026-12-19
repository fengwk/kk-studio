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
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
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
          || !saved.requestHash().equals(digest)
          || !(saved.payload() instanceof UserMessageCommandPayload message)
          || message.identity() == null) {
        throw conflict(
            HarnessConflictReason.IDEMPOTENCY_KEY_REUSED,
            "key does not match the accepted request");
      }
      return receipt(root, saved, message);
    }

    var state = tx.entries().loadCurrent(root.headEntryId());
    var queued = tx.commands().listQueued(root.id());
    TurnIdentity identity;
    UUID appendTo = null;
    boolean clearYolo = false;
    if (command instanceof TurnCommand.Start start) {
      if (!start.expectedHeadEntryId().equals(root.headEntryId())) {
        throw conflict(HarnessConflictReason.TURN_HEAD_CHANGED, "thread head no longer matches");
      }
      if (!queued.isEmpty()
          || busyAtHead(root, state)
          || tx.joins().countIncompleteChildren(root.id()) > 0
          || tx.joins().hasIncompleteOwnerChild(root.id())
          || tx.threads().listByRoot(root.id()).stream()
              .anyMatch(thread -> ExecutionExitLedger.hasUnconfirmed(tx, thread.id()))) {
        throw conflict(HarnessConflictReason.TURN_BUSY, "execution root is busy");
      }
      identity = freezeStart(tx, root, start, drivers, tx.freezeAuthorizationEpoch());
      clearYolo = root.yoloEnabled() && !start.actorId().equals(root.yoloEnabledBy());
    } else {
      var append = (TurnCommand.Append) command;
      TurnIdentity active = TurnIdentity.active(root, state, queued);
      if (active == null
          || !active.turnId().equals(append.turnId())
          || !active.actorId().equals(append.actorId())) {
        throw conflict(
            HarnessConflictReason.TURN_TARGET_INACTIVE, "turn is not active for this actor");
      }
      appendTo = active.turnId();
      identity =
          new TurnIdentity(
              tx.nextId(),
              active.actorId(),
              active.agent(),
              active.placement(),
              active.authorizationSource(),
              root.headEntryId(),
              active.authorizationEpoch());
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
    if (start.agent().settings().execution() != null) {
      drivers.validate(start.agent().settings().execution());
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
    var prepared = preflight.prepare(session, request, List.of(), identity.agent().settings());
    AcceptCommandsValidation.requirePreflightShape(request, prepared);
    var durable =
        new UserMessageCommandPayload(
            ((UserMessageCommandPayload) prepared.getFirst().payload()).message(),
            identity,
            appendTo);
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
    return receipt(root, accepted, durable);
  }

  static Optional<TurnIdentity> acceptedAppendAuthorization(
      HarnessStore.Transaction tx, TurnCommand.Append append) {
    return tx.commands()
        .findByIdempotencyKey(append.threadId(), append.idempotencyKey())
        .filter(command -> append.actorId().equals(command.submittedBy()))
        .map(ThreadCommand::payload)
        .filter(UserMessageCommandPayload.class::isInstance)
        .map(UserMessageCommandPayload.class::cast)
        .filter(payload -> append.turnId().equals(payload.appendToTurnId()))
        .map(UserMessageCommandPayload::identity);
  }

  static boolean busyAtHead(ThreadState root, EntryCurrentState state) {
    return state.openTurnStart().isPresent()
        || (!root.executionControl().isStopped()
            && state.headIgnoringTrailingControlEntries().payload() instanceof TurnEndPayload end
            && end.continueModel()
            && ownedStart(root, state.referencedTurnStartEntry()) != null);
  }

  private static TurnStartPayload ownedStart(ThreadState root, Entry entry) {
    return entry != null
            && entry.payload() instanceof TurnStartPayload start
            && start.ownerThreadId().equals(root.id())
        ? start
        : null;
  }

  static TurnIdentity current(HarnessStore.Transaction tx, ThreadState root) {
    return TurnIdentity.active(
        root, tx.entries().loadCurrent(root.headEntryId()), tx.commands().listQueued(root.id()));
  }

  /**
   * Returns the identity used to select a revocation target, including a stopped maintenance turn.
   */
  static TurnIdentity currentForRevocation(HarnessStore.Transaction tx, ThreadState root) {
    EntryCurrentState state = tx.entries().loadCurrent(root.headEntryId());
    TurnIdentity active = TurnIdentity.active(root, state, tx.commands().listQueued(root.id()));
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
      HarnessStore.Transaction tx, ThreadState root, UUID turnId, UUID actorId) {
    TurnIdentity active = current(tx, root);
    if (active == null || !active.turnId().equals(turnId) || !active.actorId().equals(actorId)) {
      throw conflict(
          HarnessConflictReason.TURN_TARGET_INACTIVE, "turn is not active for this actor");
    }
    return active;
  }

  static TurnReceipt receipt(
      ThreadState root, ThreadCommand command, UserMessageCommandPayload message) {
    UUID turnId =
        message.appendToTurnId() == null ? message.identity().turnId() : message.appendToTurnId();
    return new TurnReceipt(root.sessionId(), root.id(), command.sequence(), turnId);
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
