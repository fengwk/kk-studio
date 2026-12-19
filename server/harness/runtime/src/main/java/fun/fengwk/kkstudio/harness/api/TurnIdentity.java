package fun.fengwk.kkstudio.harness.api;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Immutable execution facts supplied by the platform before the Harness lock is entered. */
public record TurnIdentity(
    UUID turnId,
    UUID actorId,
    AgentSnapshot agent,
    Placement placement,
    String authorizationSource,
    UUID acceptedHeadEntryId,
    Long acceptedAtEpochMillis) {

  public TurnIdentity(
      UUID turnId,
      UUID actorId,
      AgentSnapshot agent,
      Placement placement,
      String authorizationSource,
      UUID acceptedHeadEntryId) {
    this(turnId, actorId, agent, placement, authorizationSource, acceptedHeadEntryId, null);
  }

  public TurnIdentity {
    Objects.requireNonNull(turnId, "turnId");
    Objects.requireNonNull(actorId, "actorId");
    Objects.requireNonNull(agent, "agent");
    Objects.requireNonNull(authorizationSource, "authorizationSource");
    Objects.requireNonNull(acceptedHeadEntryId, "acceptedHeadEntryId");
  }

  /** Derives the current explicit turn from one coherent Thread snapshot. */
  public static TurnIdentity active(
      ThreadState thread, EntryCurrentState state, List<ThreadCommand> queued) {
    if (thread.executionControl().isStopped()) {
      return null;
    }
    Entry anchor = state.openTurnStartEntry();
    if (anchor == null
        && state.headIgnoringTrailingControlEntries().payload() instanceof TurnEndPayload end
        && end.continueModel()
        && state.referencedTurnStartEntry().payload() instanceof TurnStartPayload start
        && start.ownerThreadId().equals(thread.id())) {
      anchor = state.referencedTurnStartEntry();
    }
    if (anchor != null) {
      return anchor.payload() instanceof TurnStartPayload start
              && start.ownerThreadId().equals(thread.id())
          ? start.identity()
          : null;
    }
    for (ThreadCommand command : queued) {
      if (command.payload() instanceof UserMessageCommandPayload message
          && message.identity() != null) {
        return message.identity();
      }
    }
    return null;
  }

  /** Parameters are an opaque, immutable serialization and must not contain credentials. */
  public record AgentSnapshot(
      UUID agentId,
      UUID ownerId,
      String version,
      String driverId,
      BranchSettings settings,
      String effectiveParameters) {

    public AgentSnapshot {
      Objects.requireNonNull(agentId, "agentId");
      Objects.requireNonNull(ownerId, "ownerId");
      Objects.requireNonNull(version, "version");
      Objects.requireNonNull(driverId, "driverId");
      Objects.requireNonNull(settings, "settings");
      Objects.requireNonNull(effectiveParameters, "effectiveParameters");
    }
  }

  public record Placement(UUID environmentId, String cwd) {

    public Placement {
      Objects.requireNonNull(environmentId, "environmentId");
      Objects.requireNonNull(cwd, "cwd");
    }
  }
}
