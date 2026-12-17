package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;

import java.util.UUID;

/** Resolves a currently authorized Catalog Agent into its immutable Harness snapshot. */
@FunctionalInterface
public interface AgentSnapshotResolver {
  TurnIdentity.AgentSnapshot resolve(UUID agentId, @Nullable ExecutionSelection modelOverride);
}
