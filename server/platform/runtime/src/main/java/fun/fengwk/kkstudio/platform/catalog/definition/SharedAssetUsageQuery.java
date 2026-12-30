package fun.fengwk.kkstudio.platform.catalog.definition;

import java.util.List;

/**
 * Product-agnostic read port returning how many active shared scopes reference an owner's Agent.
 */
public interface SharedAssetUsageQuery {

  /** Counts active shared scopes visible to the owner that currently share the given Agent. */
  int visibleSharedAgentCount(Long userId, Long agentId);

  /** Active shared scopes that currently share the owner's Agent. */
  List<Long> sharedAgentSpaceIds(Long userId, Long agentId);
}
