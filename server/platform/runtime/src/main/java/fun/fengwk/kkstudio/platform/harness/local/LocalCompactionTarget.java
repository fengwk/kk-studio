package fun.fengwk.kkstudio.platform.harness.local;

import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.HistoryStartPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;

import java.util.Optional;
import java.util.UUID;

/** Finds the Local execution snapshot immediately preceding an idle native compaction. */
public final class LocalCompactionTarget {

  private LocalCompactionTarget() {}

  public static Optional<TurnIdentity> find(EntryPath path, UUID threadId) {
    for (Entry entry : path.entries().reversed()) {
      if (!(entry.payload() instanceof HistoryStartPayload start)
          || start instanceof CompactionStartPayload) {
        continue;
      }
      if (!threadId.equals(start.ownerThreadId())) {
        return Optional.empty();
      }
      if (start instanceof TurnStartPayload turn
          && turn.reason() != TurnStartReason.INPUT
          && turn.reason() != TurnStartReason.CONTINUATION) {
        continue;
      }
      TurnIdentity identity = start.identity();
      if (identity == null || !LocalAgentDriver.ID.equals(identity.agent().driverId())) {
        return Optional.empty();
      }
      return Optional.of(identity);
    }
    return Optional.empty();
  }
}
