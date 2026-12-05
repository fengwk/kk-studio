package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.spi.TurnInputs;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.ItemKind;

import java.util.Objects;
import java.util.UUID;

/** Resolves current platform facts needed to start a Harness turn. */
public final class HarnessTurnInputs implements TurnInputs {

  /** Current Catalog lookup; credentials must never be included in the returned snapshot. */
  @FunctionalInterface
  public interface AgentSnapshotResolver {
    TurnIdentity.AgentSnapshot resolve(UUID agentId, @Nullable ExecutionSelection modelOverride);
  }

  private final AgentSnapshotResolver agents;
  private final ChatSpaceRelations chatSpaces;

  public HarnessTurnInputs(AgentSnapshotResolver agents, ChatSpaceRelations chatSpaces) {
    this.agents = Objects.requireNonNull(agents, "agents");
    this.chatSpaces = Objects.requireNonNull(chatSpaces, "chatSpaces");
  }

  @Override
  public TurnIdentity.AgentSnapshot agent(
      UUID agentId, @Nullable ExecutionSelection modelOverride) {
    return agents.resolve(agentId, modelOverride);
  }

  @Override
  public TurnIdentity.@Nullable Placement placement(UUID sessionId) {
    return chatSpaces
        .placement(ItemKind.SESSION, sessionId)
        .filter(placement -> placement.environmentId() != null)
        .map(placement -> new TurnIdentity.Placement(placement.environmentId(), placement.cwd()))
        .orElse(null);
  }
}
