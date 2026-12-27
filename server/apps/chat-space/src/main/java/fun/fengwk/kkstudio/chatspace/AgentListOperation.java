package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentSharedProjection;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;

import java.util.List;
import java.util.UUID;

/** Keyset-paged Agents usable in the current space, projected without configuration or secrets. */
@Component
class AgentListOperation implements ExecutionOperations.Operation {
  private static final int PAGE_SIZE = 100;

  private record Cursor(UUID space, @Nullable UUID after) {
    String encode() {
      return space + ":" + (after == null ? "-" : after);
    }
  }

  private record Response(List<AgentSharedProjection> items, @Nullable String nextCursor) {}

  private final SpaceAccess access;
  private final ChatSpaceShares shares;
  private final SpaceDirectoryInputs directory;
  private final AgentService agents;
  private final ObjectMapper json;

  AgentListOperation(
      SpaceAccess access,
      ChatSpaceShares shares,
      SpaceDirectoryInputs directory,
      AgentService agents,
      ObjectMapper json) {
    this.access = access;
    this.shares = shares;
    this.directory = directory;
    this.agents = agents;
    this.json = json;
  }

  @Override
  public String name() {
    return "agent.list";
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
  public ExecutionResult execute(Execution execution, List<String> args) {
    Cursor cursor;
    try {
      cursor = readCursor(execution.space(), args);
    } catch (IllegalArgumentException ex) {
      return AgentDiscoverySupport.invalid();
    }
    if (!AgentDiscoverySupport.hasPlacement(execution, access)) {
      return AgentDiscoverySupport.forbidden();
    }

    List<UUID> shared = shares.sharedAgents(execution.actor(), execution.space());
    List<AgentSharedProjection.Key> candidates =
        directory.agentPage(execution.actor(), shared, cursor.after(), PAGE_SIZE + 1);
    String next = null;
    List<AgentSharedProjection.Key> page = candidates;
    if (candidates.size() > PAGE_SIZE) {
      page = candidates.subList(0, PAGE_SIZE);
      next = new Cursor(cursor.space(), page.getLast().id()).encode();
    }
    List<AgentSharedProjection> items =
        agents.sharedProjections(page).stream()
            .filter(agent -> access.canUseAgent(execution.actor(), agent.id(), execution.space()))
            .toList();
    if (!AgentDiscoverySupport.hasPlacement(execution, access)) {
      return AgentDiscoverySupport.forbidden();
    }
    return ExecutionOperations.success(json, new Response(items, next));
  }

  private static Cursor readCursor(UUID space, List<String> args) {
    if (args.isEmpty()) {
      return new Cursor(space, null);
    }
    if (args.size() != 2 || !"--cursor".equals(args.getFirst()) || args.get(1).length() > 128) {
      throw new IllegalArgumentException("invalid cursor arguments");
    }
    String[] fields = args.get(1).split(":", -1);
    UUID after = fields.length == 2 ? Uuids.parseCanonicalOrNull(fields[1]) : null;
    if (after == null) {
      throw new IllegalArgumentException("invalid cursor");
    }
    Cursor cursor = new Cursor(space, after);
    if (!fields[0].equals(space.toString()) || !cursor.encode().equals(args.get(1))) {
      throw new IllegalArgumentException("invalid cursor scope");
    }
    return cursor;
  }
}
