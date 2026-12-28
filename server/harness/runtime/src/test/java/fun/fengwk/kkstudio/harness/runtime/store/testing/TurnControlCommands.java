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
import java.util.UUID;

/** Frozen identities and caller commands for seeded executable turns. */
public final class TurnControlCommands {
  public static final UUID ACCOUNT_ACTOR = new UUID(0L, 9101L);
  public static final UUID ACCOUNT_AGENT_OWNER = new UUID(0L, 9102L);
  public static final UUID ACCOUNT_ENV_OWNER = new UUID(0L, 9103L);

  private TurnControlCommands() {}

  public static TurnIdentity identity(
      UUID entryId, UUID threadId, UUID acceptedHead, BranchSettings settings) {
    return new TurnIdentity(
        entryId,
        ACCOUNT_ACTOR,
        new UUID(0L, 999L),
        new TurnIdentity.AgentRef(
            settings.agentId(),
            ACCOUNT_AGENT_OWNER,
            settings.execution() == null ? "fake" : settings.execution().driver()),
        new TurnIdentity.Placement(threadId, ACCOUNT_ENV_OWNER, "/"),
        List.of(),
        0);
  }

  public static TurnIdentity identity(HarnessRuntime runtime, UUID threadId) {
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
        identity.turnId(),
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
    return new TurnToolApprovalCommand(identity.actorId(), identity.turnId(), command);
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
        identity.turnId(),
        command.questionId(),
        command.submissionId(),
        command.actor(),
        command.declined(),
        command.answers());
  }
}
