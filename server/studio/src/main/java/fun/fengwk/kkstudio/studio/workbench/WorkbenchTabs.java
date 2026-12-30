package fun.fengwk.kkstudio.studio.workbench;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

@Service
public class WorkbenchTabs {
  public static final String CHANNEL = "workbench_tabs_changed";
  private final JdbcClient db;
  private final StudioUserLock users;
  private final TransactionTemplate writes;
  private final IdGenerator ids;
  private final ObjectMapper json;
  private final NotificationBus notifications;

  public WorkbenchTabs(
      JdbcClient db,
      StudioUserLock users,
      TransactionTemplate writes,
      IdGenerator ids,
      ObjectMapper json,
      NotificationBus notifications) {
    this.db = db;
    this.users = users;
    this.writes = writes;
    this.ids = ids;
    this.json = json;
    this.notifications = notifications;
  }

  private TabDTO row(ResultSet rs, int index) throws SQLException {
    return new TabDTO(
        rs.getString("id"),
        rs.getString("title"),
        rs.getInt("position"),
        json.readValue(rs.getString("layout"), ObjectNode.class),
        rs.getString("version"));
  }

  List<TabDTO> list(long user) {
    return db.sql("select * from workbench_tab where user_id=? order by position")
        .param(user)
        .query(this::row)
        .list();
  }

  // Serialize mutations even for the first append. Positions are zero-based and dense.
  private void lock(long user) {
    if (!users.shareEnabled(user)) {
      throw DomainException.forbidden("ACCOUNT_DISABLED", "Account is unavailable");
    }
    db.sql("select true from pg_advisory_xact_lock(hashtextextended(?, 0))")
        .param("workbench-tabs:" + user)
        .query(Boolean.class)
        .single();
  }

  private int count(long user) {
    return db.sql("select count(*) from workbench_tab where user_id=?")
        .param(user)
        .query(Integer.class)
        .single();
  }

  TabDTO create(long user, JsonNode body) {
    TabInput.fields(body, "title", "layout");
    String title = TabInput.title(body);
    ObjectNode layout = TabInput.layout(body.path("layout"));
    return writes.execute(
        status -> {
          lock(user);
          TabDTO tab =
              db.sql(
                      "insert into workbench_tab(id,user_id,title,position,layout,version) values (?,?,?,?,?::jsonb,1) returning *")
                  .params(ids.nextId(), user, title, count(user), layout.toString())
                  .query(this::row)
                  .single();
          notifications.publish(CHANNEL, Long.toString(user));
          return tab;
        });
  }

  private TabDTO current(long user, long id, long expected) {
    lock(user);
    TabDTO tab =
        db.sql("select * from workbench_tab where user_id=? and id=?")
            .params(user, id)
            .query(this::row)
            .optional()
            .orElseThrow(() -> DomainException.notFound("workbench_tab"));
    long version = Long.parseLong(tab.version());
    if (version != expected) {
      throw DomainException.versionConflict("workbench_tab", expected, version);
    }
    return tab;
  }

  TabDTO patch(long user, String tabId, JsonNode body) {
    long id = TabInput.positive(tabId);
    TabInput.fields(body, "expectedVersion", "title", "layout", "position");
    long expected = TabInput.positive(TabInput.text(body.path("expectedVersion"), 19));
    TabInput.require(body.size() > 1);
    String title = TabInput.title(body);
    ObjectNode layout = body.has("layout") ? TabInput.layout(body.get("layout")) : null;
    JsonNode position = body.path("position");
    TabInput.require(
        !body.has("position")
            || (position.isIntegralNumber()
                && position.canConvertToInt()
                && position.intValue() >= 0));
    return writes.execute(
        status -> {
          var old = current(user, id, expected);
          int from = old.position();
          int to = body.has("position") ? position.intValue() : from;
          if (from != to) {
            TabInput.require(to < count(user));
            // The unique (user_id,position) constraint is deferred until commit.
            shift(user, Math.min(from, to), Math.max(from, to), id, Integer.compare(from, to));
          }
          var result =
              db.sql(
                      """
          update workbench_tab set position=?,title=?,layout=?::jsonb,
          version=version+1,updated_at=current_timestamp where user_id=? and id=? returning *
          """)
                  .params(
                      to,
                      body.has("title") ? title : old.title(),
                      (layout == null ? old.layout() : layout).toString(),
                      user,
                      id)
                  .query(this::row)
                  .single();
          notifications.publish(CHANNEL, Long.toString(user));
          return result;
        });
  }

  private void shift(long user, int start, int end, long except, int delta) {
    db.sql(
            """
        update workbench_tab set position=position+?,version=version+1,updated_at=current_timestamp
        where user_id=? and position between ? and ? and id<>?
        """)
        .params(delta, user, start, end, except)
        .update();
  }

  void delete(long user, String tabId, String expectedVersion) {
    long id = TabInput.positive(tabId);
    long expected = TabInput.positive(expectedVersion);
    writes.executeWithoutResult(
        status -> {
          var old = current(user, id, expected);
          db.sql("delete from workbench_tab where user_id=? and id=?").params(user, id).update();
          shift(user, old.position(), Integer.MAX_VALUE, id, -1);
          notifications.publish(CHANNEL, Long.toString(user));
        });
  }
}
