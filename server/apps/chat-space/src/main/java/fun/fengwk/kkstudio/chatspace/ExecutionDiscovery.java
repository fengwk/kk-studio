package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryQuery.Kind;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryQuery.Row;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryQuery.Scope;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryQuery.Target;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryQuery.WindowRow;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryResult.Account;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryResult.Collections;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryResult.Detail;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryResult.Item;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryResult.Matches;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryResult.Named;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryResult.Rejected;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryResult.Show;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryResult.Space;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryResult.Window;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryResult.Workspace;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
class ExecutionDiscovery {
  private static final Target CONTAINERS = new Target(Scope.CONTAINERS, null);
  private static final Target ENVIRONMENTS = new Target(Scope.ENVIRONMENTS, null);
  private static final int SHOW_ANCESTORS = 8;

  private final ExecutionDiscoveryQuery query;
  private final SpaceAccess access;
  private final ThreadWorkspaces workspaces;
  private final EnvironmentService environments;

  sealed interface Request {}

  enum Summary implements Request {
    SPACE,
    ACCOUNT,
    COLLECTIONS
  }

  record Inspect(Long id) implements Request {}

  record Browse(Target target, @Nullable String name, @Nullable Long from, int limit)
      implements Request {}

  ExecutionDiscovery(
      ExecutionDiscoveryQuery query,
      SpaceAccess access,
      ThreadWorkspaces workspaces,
      EnvironmentService environments) {
    this.query = query;
    this.access = access;
    this.workspaces = workspaces;
    this.environments = environments;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ExecutionDiscoveryResult read(Execution execution, boolean personal, Request request) {
    Long actor = execution.actor();
    Long space = execution.space();
    String spaceName = query.activeSpace(space).orElse(null);
    var directory =
        access
            .visiblePlacement(actor, execution.rootSession())
            .filter(
                p -> space.equals(p.spaceId()) && execution.environment().equals(p.environmentId()))
            .flatMap(p -> workspaces.find(execution.rootThread()))
            .filter(
                d ->
                    execution.rootSession().equals(d.sessionId())
                        && execution.environment().equals(d.environmentId())
                        && execution.cwd().equals(d.cwd()))
            .orElse(null);
    if (spaceName == null
        || directory == null
        || query
            .item(
                actor,
                space,
                new Target(Scope.SESSION, execution.rootSession()),
                false,
                execution.rootThread())
            .isEmpty()) {
      return Rejected.FORBIDDEN;
    }
    var view = new View(execution, personal);
    return switch (request) {
      case Summary.SPACE -> view.show(spaceName, directory);
      case Summary.ACCOUNT -> query
          .account(actor)
          .<ExecutionDiscoveryResult>map(Account::new)
          .orElse(Rejected.FORBIDDEN);
      case Summary.COLLECTIONS -> new Collections(
          personal
              ? List.of("agents", "environments")
              : List.of("topics", "agents", "environments"));
      case Inspect inspect -> view.detail(inspect.id());
      case Browse browse -> view.page(browse);
    };
  }

  private final class View {
    private final Execution execution;
    private final Long actor;
    private final Long space;
    private final boolean personal;
    private Set<Long> online = Set.of();

    View(Execution execution, boolean personal) {
      this.execution = execution;
      this.actor = execution.actor();
      this.space = execution.space();
      this.personal = personal;
    }

    ExecutionDiscoveryResult page(Browse browse) {
      Target target = browse.target();
      if (target.id() != null) {
        Row container = query.item(actor, space, CONTAINERS, false, target.id()).orElse(null);
        if (container == null) {
          return Rejected.UNAVAILABLE;
        }
        target =
            new Target(
                container.kind() == Kind.GROUP ? Scope.GROUP : Scope.SESSION, container.id());
      }
      String name = browse.name();
      Long from = browse.from();
      if (from != null && !query.contains(actor, space, target, personal, name, from)) {
        return Rejected.UNAVAILABLE;
      }
      List<Row> rows = query.page(actor, space, target, personal, name, from, browse.limit() + 1);
      var page = rows.subList(0, Math.min(rows.size(), browse.limit()));
      var counts = name == null ? counts(page) : Map.<Long, Long>of();
      if (name == null) {
        loadOnline(page);
      }
      var items =
          page.stream()
              .map(row -> item(row, name == null, true, counts.get(row.id()), null))
              .toList();
      return new Matches(items, rows.size() > page.size());
    }

    ExecutionDiscoveryResult detail(Long id) {
      Row row =
          query
              .item(
                  actor, space, new Target(personal ? Scope.ASSETS : Scope.ALL, null), personal, id)
              .orElse(null);
      if (row == null) {
        return Rejected.UNAVAILABLE;
      }
      Row environment =
          row.environmentId() == null
              ? null
              : query.item(actor, space, ENVIRONMENTS, personal, row.environmentId()).orElse(null);
      Named group =
          row.kind() == Kind.THREAD && row.parentId() != null
              ? query
                  .item(actor, space, CONTAINERS, false, row.parentId())
                  .map(ExecutionDiscovery::parent)
                  .orElse(null)
              : null;
      if (row.kind() == Kind.AGENT && environment != null) {
        loadOnline(List.of(environment));
      } else if (row.kind() == Kind.ENVIRONMENT) {
        loadOnline(List.of(row));
      }
      var childCounts = row.kind() == Kind.GROUP ? query.childCounts(space, id) : null;
      return new Detail(
          item(row, true, true, counts(List.of(row)).get(id), null),
          group,
          environment == null ? null : new Named(environment.id(), environment.name()),
          row.mode(),
          row.driver(),
          row.kind() == Kind.AGENT && environment != null
              ? online.contains(environment.id())
              : null,
          row.ownerId(),
          row.ownerId() == null ? null : !actor.equals(row.ownerId()),
          childCounts == null ? null : childCounts.groups(),
          childCounts == null ? null : childCounts.sessions());
    }

    Show show(String name, ThreadWorkspaces.Directory directory) {
      var ancestors = query.ancestors(space, execution.rootSession(), SHOW_ANCESTORS);
      List<Long> focus =
          new ArrayList<>(
              ancestors.reversed().stream().map(ExecutionDiscoveryQuery.Ancestor::id).toList());
      focus.add(execution.rootSession());
      var rows = query.topicWindows(space, focus, execution.rootThread());
      var windows = rows.stream().collect(Collectors.groupingBy(WindowRow::focus));
      var counts = counts(rows.stream().map(WindowRow::item).toList());
      var topics = window(windows.get(execution.rootThread()), counts, null, null, false);
      for (Long id : focus.reversed()) {
        topics = window(windows.get(id), counts, id, topics, false);
      }
      var agents =
          window(
              query.assetWindow(actor, space, Scope.AGENTS, execution.agent()),
              Map.of(),
              null,
              null,
              false);
      var envRows = query.assetWindow(actor, space, Scope.ENVIRONMENTS, execution.environment());
      loadOnline(envRows.stream().map(WindowRow::item).toList());
      var envs = window(envRows, Map.of(), null, null, true);
      long omitted = ancestors.isEmpty() ? 0 : ancestors.getFirst().total() - ancestors.size();
      String cwd = directory.cwd();
      boolean truncated = cwd.codePointCount(0, cwd.length()) > 1024;
      return new Show(
          new Space(
              space,
              name,
              Map.of("topics", topics, "agents", agents, "environments", envs),
              omitted),
          new Workspace(
              directory.mode().name(),
              truncated ? cwd.substring(0, cwd.offsetByCodePoints(0, 1024)) : cwd,
              truncated));
    }

    private Window window(
        List<WindowRow> rows,
        Map<Long, Long> counts,
        @Nullable Long expand,
        @Nullable Window children,
        boolean status) {
      if (rows.isEmpty()) {
        return new Window(List.of(), 0, 0);
      }
      return new Window(
          rows.stream()
              .map(
                  r ->
                      item(
                          r.item(),
                          status,
                          false,
                          counts.get(r.item().id()),
                          r.item().id().equals(expand) ? children : null))
              .toList(),
          rows.getFirst().rowNumber() - 1,
          rows.getLast().total() - rows.getLast().rowNumber());
    }

    private Map<Long, Long> counts(List<Row> rows) {
      return query.threadCounts(
          space,
          rows.stream().filter(r -> r.kind() == Kind.SESSION).map(Row::id).distinct().toList());
    }

    private Item item(
        Row r, boolean summaries, boolean parent, @Nullable Long count, @Nullable Window children) {
      boolean current =
          switch (r.kind()) {
            case THREAD -> r.id().equals(execution.rootThread());
            case AGENT -> r.id().equals(execution.agent());
            case ENVIRONMENT -> r.id().equals(execution.environment());
            default -> false;
          };
      return new Item(
          r.kind(),
          r.id(),
          r.name(),
          current,
          parent ? parent(r) : null,
          count,
          summaries ? r.description() : null,
          summaries && r.descriptionTruncated() ? true : null,
          summaries && r.kind() == Kind.ENVIRONMENT ? online.contains(r.id()) : null,
          children);
    }

    private void loadOnline(List<Row> rows) {
      var ids = rows.stream().filter(r -> r.kind() == Kind.ENVIRONMENT).map(Row::id).toList();
      if (!ids.isEmpty()) {
        online = environments.onlineIds(ids);
      }
    }
  }

  private static @Nullable Named parent(Row row) {
    return row.parentId() == null || row.parentName() == null
        ? null
        : new Named(row.parentId(), row.parentName());
  }
}
