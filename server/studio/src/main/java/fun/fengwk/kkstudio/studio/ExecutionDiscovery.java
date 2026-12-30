package fun.fengwk.kkstudio.studio;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.studio.ExecutionDiscoveryQuery.Environment;
import fun.fengwk.kkstudio.studio.ExecutionDiscoveryQuery.Item;

import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
class ExecutionDiscovery {
  private final ExecutionDiscoveryQuery query;
  private final SpaceAccess access;
  private final ThreadWorkspaces workspaces;
  private final ChatSpaceService spaces;
  private final ChatSpaceResourceProjection resources;
  private final EnvironmentService environments;
  private final ObjectMapper json;

  ExecutionDiscovery(
      ExecutionDiscoveryQuery query,
      SpaceAccess access,
      ThreadWorkspaces workspaces,
      ChatSpaceService spaces,
      ChatSpaceResourceProjection resources,
      EnvironmentService environments,
      ObjectMapper json) {
    this.environments = environments;
    this.query = query;
    this.access = access;
    this.workspaces = workspaces;
    this.spaces = spaces;
    this.resources = resources;
    this.json = json;
  }

  private record Member(String userId, @Nullable String username) {}

  static Map<String, String> profile(ChatSpaceService.Space space) {
    return Map.of(
        "id",
        space.id().toString(),
        "name",
        space.title(),
        "ownerUserId",
        space.ownerUserId().toString(),
        "version",
        Long.toString(space.version()));
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ExecutionResult read(Execution execution, String name, ExecutionDiscoveryArgs args) {
    Long actor = execution.actor();
    var source =
        access
            .visiblePlacement(actor, execution.rootSession())
            .filter(
                p ->
                    execution.space().equals(p.spaceId())
                        && execution.environment().equals(p.environmentId()))
            .flatMap(p -> workspaces.find(execution.rootThread()))
            .filter(
                d ->
                    execution.rootSession().equals(d.sessionId())
                        && execution.environment().equals(d.environmentId())
                        && execution.cwd().equals(d.cwd()));
    if (source.isEmpty() || !query.publicThread(execution.rootSession(), execution.rootThread())) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    Long id = args.id();
    Long space = Objects.requireNonNullElse(args.space(), execution.space());
    return switch (name) {
      case "user.show" -> query
          .account(actor)
          .map(user -> success(Map.of("user", user)))
          .orElseGet(ExecutionDiscovery::unavailable);
      case "space.show" -> success(
          Map.of(
              "space",
              profile(spaces.requireMember(actor, Objects.requireNonNullElse(id, space)))));
      case "space.member.list" -> success(
          Map.of(
              "items",
              resources.members(actor, space).stream()
                  .map(member -> new Member(member.userId().toString(), member.username()))
                  .toList()));
      case "environment.list", "environment.show" -> {
        var rows = query.environments(actor, id);
        if (id != null && rows.isEmpty()) {
          yield unavailable();
        }
        var online = environments.onlineIds(rows.stream().map(Environment::id).toList());
        var items =
            rows.stream()
                .map(
                    env ->
                        Map.of(
                            "id",
                            env.id().toString(),
                            "name",
                            env.name(),
                            "ownerId",
                            env.ownerId().toString(),
                            "shared",
                            !env.ownerId().equals(actor),
                            "online",
                            online.contains(env.id()),
                            "current",
                            env.id().equals(execution.environment())))
                .toList();
        yield success(id == null ? Map.of("items", items) : items.getFirst());
      }
      case "thread.list" -> {
        Long session = Objects.requireNonNullElse(id, execution.rootSession());
        yield access.visiblePlacement(actor, session).isEmpty()
            ? unavailable()
            : success(Map.of("items", query.threads(session)));
      }
      case "folder.show", "session.show", "space.list" -> {
        spaces.requireMember(actor, space);
        if (name.equals("space.list")) {
          yield page(space, args);
        }
        yield query
            .item(space, name.equals("folder.show") ? "FOLDER" : "SESSION", id)
            .map(item -> success(Map.of("item", item)))
            .orElseGet(ExecutionDiscovery::unavailable);
      }
      default -> throw new IllegalArgumentException(name);
    };
  }

  private ExecutionResult page(Long space, ExecutionDiscoveryArgs args) {
    if (args.id() != null && query.item(space, "FOLDER", args.id()).isEmpty()) {
      return unavailable();
    }
    if (args.from() != null && query.anchorMissing(space, args)) {
      return unavailable();
    }
    var rows = query.page(space, args);
    int bytes = 128;
    int count = 0;
    for (Item row : rows) {
      bytes += json.writeValueAsBytes(row).length + 1;
      if (count == args.limit() || bytes > 64 * 1024) {
        break;
      }
      count++;
    }
    if (count == 0 && !rows.isEmpty()) {
      return unavailable();
    }
    var items = rows.subList(0, count);
    return success(
        new Page(
            items,
            count < rows.size() ? items.getLast().id().toString() : null,
            count < Math.min(rows.size(), args.limit())));
  }

  private record Page(
      List<Item> items,
      @JsonInclude(JsonInclude.Include.ALWAYS) @Nullable String nextFrom,
      boolean budgetLimited) {}

  private ExecutionResult success(Object body) {
    return ExecutionOperations.success(json, body);
  }

  private static ExecutionResult unavailable() {
    return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE);
  }
}
