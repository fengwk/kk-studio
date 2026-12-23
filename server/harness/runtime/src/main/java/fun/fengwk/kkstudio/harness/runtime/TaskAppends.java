package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.TaskAppendReceipt;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Atomic task append acceptance: acquire the execution tree lock before replay or liveness checks.
 */
final class TaskAppends {
  private TaskAppends() {}

  static UUID key(UUID invocationId) {
    return UUID.nameUUIDFromBytes(("task.append:" + invocationId).getBytes(StandardCharsets.UTF_8));
  }

  static Optional<TaskAppendReceipt> accept(
      HarnessStore.Transaction tx,
      SubagentTaskRequest request,
      DriverRegistry drivers,
      boolean replayOnly) {
    if (request.resumeThreadId() == null) {
      return Optional.empty();
    }
    var locked = ThreadTreeLocking.lockTreeAndAncestors(tx, request.resumeThreadId(), false, null);
    var child = locked.threads.get(request.resumeThreadId());
    if (child == null || !Objects.equals(child.parentThreadId(), request.parentThreadId())) {
      throw new IllegalArgumentException("subagent thread does not belong to this parent");
    }
    UUID key = key(request.invocationId());
    var saved = tx.commands().findByIdempotencyKey(child.id(), key);
    List<ThreadJoin> joins = tx.joins().loadByChild(child.id());
    if (saved.isPresent()) {
      var command = saved.get();
      if (!command.requestHash().equals(request.requestHash())
          || !(command.payload() instanceof UserMessageCommandPayload message)
          || message.appendToTurnId() == null) {
        throw new IllegalArgumentException(
            "task invocation was already accepted for a different append");
      }
      ThreadJoin original =
          joins.stream()
              .filter(join -> join.sourceCommandSequence() < command.sequence())
              .reduce((left, right) -> right)
              .orElseThrow();
      return Optional.of(
          new TaskAppendReceipt(original.invocationId(), child.id(), child.sessionId(), true));
    }
    if (replayOnly) {
      return Optional.empty();
    }
    var parent = locked.threads.get(request.parentThreadId());
    if (parent == null || parent.executionControl().isStopped()) {
      throw new IllegalArgumentException(
          "parent execution is stopped; cannot append to its subagent");
    }
    var live =
        tx.joins().loadIncomplete(child.id()).stream()
            .filter(join -> request.parentThreadId().equals(join.parentThreadId()))
            .findFirst();
    if (live.isEmpty()) {
      return Optional.empty();
    }
    ThreadJoin job = live.get();
    if (request.subagentType() != null && !request.subagentType().equals(job.agent())) {
      throw new IllegalArgumentException("cannot change the role of an existing subagent thread");
    }
    if (request.maxTurns() != null) {
      throw new IllegalArgumentException(
          "max_turns does not apply when appending to a running task");
    }
    var activity = ExecutionActivity.read(tx, child, drivers);
    var identity = activity.identity();
    if (child.executionControl().isStopped() || identity == null) {
      throw new IllegalArgumentException(
          "subagent execution is stopped or its identity is inactive; wait for convergence before continuing");
    }
    var payload =
        new UserMessageCommandPayload(
            AgentMessage.user(request.prompt()), identity, identity.turnId());
    AcceptCommandsControl.acceptOnLockedThread(
        tx,
        child,
        new AcceptCommandsTarget.Thread(child.id(), null, null),
        List.of(new NewThreadCommand(payload, key, request.requestHash())),
        AcceptancePreflight.IDENTITY,
        null,
        identity.actorId(),
        drivers);
    return Optional.of(
        new TaskAppendReceipt(job.invocationId(), child.id(), child.sessionId(), false));
  }
}
