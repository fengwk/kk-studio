package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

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
    var locked = ThreadTreeLocking.lockTreeAndAncestors(tx, command.threadId());
    ThreadState root = locked.get(command.threadId());
    if (root == null) {
      throw DomainException.notFound("thread", "thread does not exist");
    }
    if (!root.id().equals(root.rootThreadId())) {
      throw DomainException.validation("threadId", "turn input requires the execution root");
    }
    var input = new UserMessageCommandPayload(command.message());
    String digest = requestDigest(command, input);
    var existing =
        tx.commands().findByIdempotencyKey(root.id(), command.keyKind(), command.idempotencyKey());
    if (existing.isPresent()) {
      var saved = existing.get();
      requireMatchingRequest(saved, command.actorId(), digest);
      return receipt(tx, root, saved);
    }

    var activity = ExecutionActivity.read(tx, root, drivers);
    TurnIdentity identity;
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
          || !active.controlId().equals(append.controlId())
          || !active.actorId().equals(append.actorId())) {
        throw conflict(
            HarnessConflictReason.TURN_TARGET_INACTIVE, "turn is not active for this actor");
      }
      identity = active;
    }
    return accept(tx, root, command, preflight, input, digest, identity, clearYolo, tx.now());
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
        start.spaceId(),
        start.agent(),
        start.placement(),
        List.of(),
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
      boolean clearYolo,
      Instant now) {
    AgentMessage preparedMessage = preflight.prepare(root.sessionId(), input.message());
    String preparationJson =
        command instanceof TurnCommand.Start start ? start.preparationJson() : null;
    BranchSettings settings =
        command instanceof TurnCommand.Start start
            ? new BranchSettings(start.agent().agentId(), start.modelOverride())
            : null;
    var durable =
        new UserMessageCommandPayload(preparedMessage, identity, settings, preparationJson);
    ThreadCommand accepted =
        ThreadInputs.accept(
            tx,
            root,
            durable,
            command.keyKind(),
            command.idempotencyKey(),
            digest,
            identity.actorId(),
            clearYolo,
            now);
    return receipt(tx, root, accepted);
  }

  static Optional<TurnIdentity> acceptedAppendAuthorization(
      HarnessStore.Transaction tx, TurnCommand.Append append) {
    String digest = requestDigest(append, new UserMessageCommandPayload(append.message()));
    return tx.commands()
        .findByIdempotencyKey(append.threadId(), append.keyKind(), append.idempotencyKey())
        .filter(command -> matchesRequest(command, append.actorId(), digest))
        .map(command -> CommandTurns.identity(tx, command))
        .filter(identity -> append.actorId().equals(identity.actorId()))
        .filter(identity -> append.controlId().equals(identity.controlId()));
  }

  /** Rejects an append whose idempotency key was already used by a different request or actor. */
  static void rejectAppendKeyReuse(HarnessStore.Transaction tx, TurnCommand.Append append) {
    String digest = requestDigest(append, new UserMessageCommandPayload(append.message()));
    tx.commands()
        .findByIdempotencyKey(append.threadId(), append.keyKind(), append.idempotencyKey())
        .ifPresent(saved -> requireMatchingRequest(saved, append.actorId(), digest));
  }

  private static boolean matchesRequest(ThreadCommand saved, Long actorId, String digest) {
    return Objects.equals(saved.submittedBy(), actorId) && saved.requestHash().equals(digest);
  }

  private static void requireMatchingRequest(ThreadCommand saved, Long actorId, String digest) {
    if (!matchesRequest(saved, actorId, digest)) {
      throw conflict(
          HarnessConflictReason.IDEMPOTENCY_KEY_REUSED, "key does not match the accepted request");
    }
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
    return currentForRevocation(root, new ThreadStatusReader(drivers).read(tx, root));
  }

  static TurnIdentity currentForRevocation(ThreadState root, ThreadStatusReader.Current current) {
    TurnIdentity active = current.activity().identity();
    if (active != null || !root.executionControl().isStopped()) {
      return active;
    }
    Entry openCompaction = current.entryState().openCompactionStartEntry();
    if (openCompaction != null
        && openCompaction.payload() instanceof CompactionStartPayload start
        && start.ownerThreadId().equals(root.id())
        && start.compaction().joinInvocationId() != null) {
      return start.identity();
    }
    return null;
  }

  static TurnIdentity requireActor(
      HarnessStore.Transaction tx,
      ThreadState root,
      Long controlId,
      Long actorId,
      DriverRegistry drivers) {
    TurnIdentity active = current(tx, root, drivers);
    if (active == null
        || !active.controlId().equals(controlId)
        || !active.actorId().equals(actorId)) {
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
    return new TurnReceipt(root.sessionId(), root.id(), command.sequence(), identity.controlId());
  }

  static String requestDigest(TurnCommand command, UserMessageCommandPayload input) {
    var scope = HarnessJson.STRICT_DECIMAL.createArrayNode();
    switch (command) {
      case TurnCommand.Start start -> {
        scope
            .add("START_TURN")
            .add(start.expectedHeadEntryId().toString())
            .add(start.agent().agentId().toString());
        scope.add(HarnessJson.STRICT_DECIMAL.valueToTree(start.modelOverride()));
      }
      case TurnCommand.Append append -> scope
          .add("APPEND_TO_TURN")
          .add(append.controlId().toString());
    }
    scope.add(ThreadCommandPayloadJsonCodec.requestHash(input));
    return Sha256.hex(scope.toString().getBytes(StandardCharsets.UTF_8));
  }

  private static DomainException conflict(HarnessConflictReason reason, String message) {
    return DomainException.conflict(reason.name(), message);
  }
}
