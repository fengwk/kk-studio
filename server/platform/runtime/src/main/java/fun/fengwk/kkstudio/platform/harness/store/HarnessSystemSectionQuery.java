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
                + " join harness_thread t on t.session_id = e.session_id and t.id = cast(e.payload ->> 'ownerThreadId' as uuid)"
                + " and (a.thread_id = t.id or (t.kind = 'COMPACTION' and a.thread_id = t.parent_thread_id))"
                + " where e.session_id = :session and e.parent_entry_id = :entry and e.kind in ('TURN_START', 'NATIVE_LAUNCH')"
                + " order by e.sequence limit 1")
        .param("session", session)
        .param("entry", entry)
        .query(TurnAuthorizationStore.ROW)
        .optional()
        .orElse(null);
  }
}
