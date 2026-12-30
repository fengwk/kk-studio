package fun.fengwk.kkstudio.harness.runtime.store.testing;

import fun.fengwk.kkstudio.harness.api.ToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.TurnToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.TurnToolInputSubmissionCommand;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;

import java.util.List;

/** Frozen identities and caller commands for seeded executable turns. */
public final class TurnControlCommands {
  public static final Long ACCOUNT_ACTOR = TestIds.id(9101);
  public static final Long ACCOUNT_AGENT_OWNER = TestIds.id(9102);
  public static final Long ACCOUNT_ENV_OWNER = TestIds.id(9103);

  private TurnControlCommands() {}

  public static TurnIdentity identity(
      Long entryId, Long threadId, Long acceptedHead, BranchSettings settings) {
    return new TurnIdentity(
        entryId,
        ACCOUNT_ACTOR,
        TestIds.id(999),
        new TurnIdentity.AgentRef(
            settings.agentId(),
            ACCOUNT_AGENT_OWNER,
            settings.execution() == null ? "fake" : settings.execution().driver()),
        new TurnIdentity.Placement(threadId, ACCOUNT_ENV_OWNER, "/"),
        List.of(),
        0);
  }

  public static TurnIdentity identity(HarnessRuntime runtime, Long threadId) {
    return runtime.getThreadHistory(threadId).path().entries().reversed().stream()
        .filter(
            entry ->
                entry.payload() instanceof TurnStartPayload start
                    && start.ownerThreadId().equals(threadId)
                    && start.identity() != null)
        .map(entry -> ((TurnStartPayload) entry.payload()).identity())
        .findFirst()
        .orElseThrow();
  }

  public static TurnStopCommand stop(HarnessRuntime runtime, StopCommand command) {
    TurnIdentity identity =
        runtime
            .findActiveThreadTurn(command.threadId())
            .orElseGet(() -> identity(runtime, command.threadId()));
    return new TurnStopCommand(
        command.threadId(),
        identity.actorId(),
        identity.controlId(),
        command.stopRequestId(),
        command.expectedVersion());
  }

  public static TurnToolApprovalCommand approval(
      HarnessRuntime runtime, ToolApprovalCommand command) {
    TurnIdentity identity = identity(runtime, command.threadId());
    return approval(identity, command);
  }

  public static TurnToolApprovalCommand approval(
      TurnIdentity identity, ToolApprovalCommand command) {
    return new TurnToolApprovalCommand(identity.actorId(), identity.controlId(), command);
  }

  public static TurnToolInputSubmissionCommand submission(
      HarnessRuntime runtime, TurnToolInputSubmissionCommand command) {
    return submission(identity(runtime, command.threadId()), command);
  }

  public static TurnToolInputSubmissionCommand submission(
      TurnIdentity identity, TurnToolInputSubmissionCommand command) {
    return new TurnToolInputSubmissionCommand(
        command.threadId(),
        identity.actorId(),
        identity.controlId(),
        command.questionId(),
        command.submissionId(),
        command.declined(),
        command.answers());
  }
}
