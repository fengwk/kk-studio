package fun.fengwk.kkstudio.workspace;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.platform.notification.SubscriptionFanOut;
import fun.fengwk.kkstudio.workspace.dto.WorkspaceThreadDTO;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

/** Cross-node workspace invalidations. PostgreSQL only delivers notifications after commit. */
@Component
public class WorkspaceNotifications {
  public static final String WORKSPACE_CHANNEL = "workspace_workspace_changed";
  public static final String WORKSPACES_CHANNEL = "workspace_workspaces_changed";
  private final SubscriptionFanOut<Change> changes = new SubscriptionFanOut<>();
  private final SubscriptionFanOut<Change> workspacesChanges = new SubscriptionFanOut<>();
  private final SubscriptionFanOut<UUID> workspaceRemovals = new SubscriptionFanOut<>();

  public sealed interface Change permits Tree, Workspace, Threads, Workspaces, Schedules, Resync {}

  public record Tree(long treeVersion) implements Change {}

  public record Workspace(long version) implements Change {}

  public record Threads(String treeVersion, WorkspaceThreadDTO thread) implements Change {}

  public record Workspaces() implements Change {}

  public record Schedules(UUID scheduleId) implements Change {}

  public record Resync() implements Change {}

  static void notify(JdbcClient jdbc, UUID spaceId, String kind, long version) {
    jdbc.sql("select pg_notify(:channel, :payload)")
        .param("channel", WORKSPACE_CHANNEL)
        .param("payload", spaceId + ":" + kind + ":" + version)
        .query()
        .listOfRows();
  }

  public Runnable subscribe(UUID spaceId, Consumer<Change> consumer) {
    return changes.subscribe(spaceId, consumer);
  }

  public boolean hasSpaceListeners() {
    return changes.hasSubscribers();
  }

  public boolean hasSpaceListeners(UUID spaceId) {
    return changes.hasSubscribers(spaceId);
  }

  public Runnable subscribeWorkspaces(UUID userId, Consumer<Change> consumer) {
    return workspacesChanges.subscribe(Objects.requireNonNull(userId, "userId"), consumer);
  }

  public Runnable subscribeWorkspaceRemovals(UUID userId, Consumer<UUID> consumer) {
    return workspaceRemovals.subscribe(Objects.requireNonNull(userId, "userId"), consumer);
  }

  static void notifyMembership(JdbcClient jdbc, UUID workspaceId, UUID userId, boolean removed) {
    jdbc.sql("select pg_notify(:channel, :payload)")
        .param("channel", WORKSPACES_CHANNEL)
        .param("payload", userId + ":" + workspaceId + ":" + (removed ? "removed" : "added"))
        .query()
        .listOfRows();
  }

  static void notifyMembers(JdbcClient jdbc, UUID workspaceId) {
    jdbc.sql(
            "select pg_notify(:channel, user_id::text) from workspace_member where workspace_id=:workspace")
        .param("channel", WORKSPACES_CHANNEL)
        .param("workspace", workspaceId)
        .query()
        .listOfRows();
  }

  public void onWorkspacesNotification(String payload) {
    try {
      String[] fields = payload.split(":", -1);
      UUID userId = Uuids.parseCanonical(fields[0], "userId");
      if (fields.length == 1) {
        workspacesChanges.publish(userId, new Workspaces());
        return;
      }
      if (fields.length != 3) {
        throw new IllegalArgumentException("invalid workspaces notification");
      }
      UUID workspaceId = Uuids.parseCanonical(fields[1], "workspaceId");
      boolean removed =
          switch (fields[2]) {
            case "removed" -> true;
            case "added" -> false;
            default -> throw new IllegalArgumentException("invalid membership change");
          };
      if (removed) {
        workspaceRemovals.publish(userId, workspaceId);
      }
      workspacesChanges.publish(userId, new Workspaces());
    } catch (IllegalArgumentException ex) {
      resyncWorkspaces();
    }
  }

  public void onNotification(String payload) {
    UUID id;
    Change change;
    try {
      String[] fields = payload.split(":", -1);
      if (fields.length != 3 && fields.length != 4) {
        throw new IllegalArgumentException("invalid workspace notification");
      }
      id = Uuids.parseCanonical(fields[0], "workspaceId");
      long version = DecimalLongs.parseNonNegative(fields[2], "version");
      change =
          switch (fields[1]) {
            case "tree" -> new Tree(version);
            case "workspace" -> new Workspace(version);
            case "schedules" -> new Schedules(
                fields.length == 4 ? Uuids.parseCanonical(fields[3], "scheduleId") : null);
            default -> throw new IllegalArgumentException("invalid workspace notification");
          };
    } catch (IllegalArgumentException ex) {
      resync();
      return;
    }
    changes.publish(id, change);
  }

  public void threads(UUID space, String treeVersion, WorkspaceThreadDTO thread) {
    changes.publish(space, new Threads(treeVersion, thread));
  }

  static void schedules(JdbcClient jdbc, UUID space, UUID scheduleId) {
    jdbc.sql("select pg_notify(:channel, :payload)")
        .param("channel", WORKSPACE_CHANNEL)
        .param("payload", space + ":schedules:0:" + scheduleId)
        .query()
        .listOfRows();
  }

  public void resync() {
    changes.broadcast(new Resync());
  }

  public void resyncWorkspaces() {
    workspacesChanges.broadcast(new Resync());
  }
}
