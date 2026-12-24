package fun.fengwk.kkstudio.platform.catalog.definition;

import java.util.List;
import java.util.UUID;

/**
 * Product-agnostic read port returning how many active shared scopes reference an owner's Agent.
 */
public interface SharedAssetUsageQuery {

  /** Counts active shared scopes visible to the owner that currently share the given Agent. */
  int visibleSharedAgentCount(UUID userId, UUID agentId);

  /** Active shared scopes that currently share the owner's Agent. */
  List<UUID> sharedAgentSpaceIds(UUID userId, UUID agentId);
}
