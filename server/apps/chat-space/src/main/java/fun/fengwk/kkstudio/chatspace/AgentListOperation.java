package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentSharedProjection;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

  private record KeyPage(List<AgentSharedProjection.Key> keys, @Nullable UUID nextAfter) {}

  private record Response(List<AgentSharedProjection> items, @Nullable String nextCursor) {}

  private final SpaceAccess access;
  private final ThreadWorkspaces workspaces;
  private final ChatSpaceShares shares;
  private final SpaceDirectoryInputs directory;
  private final AgentService agents;
  private final ObjectMapper json;

  AgentListOperation(
      SpaceAccess access,
      ThreadWorkspaces workspaces,
      ChatSpaceShares shares,
      SpaceDirectoryInputs directory,
      AgentService agents,
      ObjectMapper json) {
    this.access = access;
    this.workspaces = workspaces;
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
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ExecutionResult execute(Execution execution, List<String> args) {
    Cursor cursor;
    try {
      cursor = readCursor(execution.space(), args);
    } catch (IllegalArgumentException ex) {
      return AgentDiscoverySupport.invalid();
    }
    if (!AgentDiscoverySupport.hasPlacement(execution, access, workspaces)) {
      return AgentDiscoverySupport.forbidden();
    }

    List<AgentSharedProjection.Key> owned =
        directory.ownedAgentPage(execution.actor(), cursor.after(), PAGE_SIZE + 1);
    List<AgentSharedProjection.Key> sharedRefs =
        shares.sharedAgentPage(execution.actor(), execution.space(), cursor.after(), PAGE_SIZE + 1);
    Set<AgentSharedProjection.Key> activeShared = directory.activeAgentKeys(sharedRefs);
    KeyPage page = mergePage(owned, sharedRefs, activeShared);
    String next = page.nextAfter() == null ? null : cursor.space() + ":" + page.nextAfter();
    return ExecutionOperations.success(
        json, new Response(agents.sharedProjections(page.keys()), next));
  }

  /** Merges two raw keyset windows and advances the cursor only through fully processed ranges. */
  private static KeyPage mergePage(
      List<AgentSharedProjection.Key> ownedRaw,
      List<AgentSharedProjection.Key> sharedRaw,
      Set<AgentSharedProjection.Key> activeShared) {
    Map<UUID, AgentSharedProjection.Key> merged = new HashMap<>();
    for (AgentSharedProjection.Key key : ownedRaw) {
      merged.put(key.id(), key);
    }
    for (AgentSharedProjection.Key key : activeShared) {
      merged.put(key.id(), key);
    }
    Comparator<UUID> ids = UuidOrder.COMPARATOR;
    boolean ownedMore = ownedRaw.size() == PAGE_SIZE + 1;
    boolean sharedMore = sharedRaw.size() == PAGE_SIZE + 1;
    UUID bound = null;
    if (ownedMore && sharedMore) {
      bound =
          ids.compare(ownedRaw.getLast().id(), sharedRaw.getLast().id()) <= 0
              ? ownedRaw.getLast().id()
              : sharedRaw.getLast().id();
    } else if (ownedMore) {
      bound = ownedRaw.getLast().id();
    } else if (sharedMore) {
      bound = sharedRaw.getLast().id();
    }
    final UUID safeThrough = bound;

    List<AgentSharedProjection.Key> window =
        merged.values().stream()
            .filter(key -> safeThrough == null || ids.compare(key.id(), safeThrough) <= 0)
            .sorted(Comparator.comparing(AgentSharedProjection.Key::id, ids))
            .toList();
    List<AgentSharedProjection.Key> page = window.stream().limit(PAGE_SIZE).toList();
    UUID nextAfter = null;
    if (window.size() > PAGE_SIZE) {
      nextAfter = page.getLast().id();
    } else if (safeThrough != null) {
      nextAfter = safeThrough;
    }
    return new KeyPage(page, nextAfter);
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
