package fun.fengwk.kkstudio.platform.harness.local;

import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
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
      if (!(entry.payload() instanceof TurnStartPayload start)) {
        continue;
      }
      if (!threadId.equals(start.ownerThreadId())) {
        return Optional.empty();
      }
      if (start.reason() != TurnStartReason.INPUT
          && start.reason() != TurnStartReason.CONTINUATION) {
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
