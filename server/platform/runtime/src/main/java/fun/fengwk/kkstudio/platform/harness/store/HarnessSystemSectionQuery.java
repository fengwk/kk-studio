package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.harness.api.history.EntryType;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.codec.HistoryEntryPayloadJsonCodec;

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
            "select payload::text from harness_entry where session_id = :session and parent_entry_id = :entry and kind = 'TURN_START' order by sequence limit 1")
        .param("session", session)
        .param("entry", entry)
        .query(String.class)
        .optional()
        .map(
            json ->
                ((TurnStartPayload)
                        new HistoryEntryPayloadJsonCodec().decode(EntryType.TURN_START, json))
                    .identity())
        .orElse(null);
  }
}
