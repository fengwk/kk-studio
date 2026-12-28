package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;

import java.util.UUID;

/** SYSTEM 属于其紧随的 TURN_START；不能借用之前步骤的授权身份。 */
@Repository
public class HarnessSystemSectionQuery {
  private final JdbcClient jdbc;

  public HarnessSystemSectionQuery(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public TurnIdentity identity(UUID session, UUID entry) {
    return jdbc.sql(
            "select "
                + TurnAuthorizationStore.selectColumns("a", "")
                + " from harness_entry e join harness_control_authorization a"
                + " on a.control_id = cast(e.payload ->> 'identity' as uuid) and a.session_id = e.session_id"
                + " where e.session_id = :session and e.parent_entry_id = :entry and e.kind = 'TURN_START'"
                + " order by e.sequence limit 1")
        .param("session", session)
        .param("entry", entry)
        .query(TurnAuthorizationStore.ROW)
        .optional()
        .orElse(null);
  }
}
