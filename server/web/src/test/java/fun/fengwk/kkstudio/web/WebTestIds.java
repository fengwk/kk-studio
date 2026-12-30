package fun.fengwk.kkstudio.web;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.concurrent.atomic.AtomicLong;

public final class WebTestIds {
  private static final AtomicLong IDS = new AtomicLong(9_007_199_254_750_000L);

  private WebTestIds() {}

  public static Long nextId() {
    return IDS.getAndIncrement();
  }

  public static void groups(JdbcTemplate jdbc, Long spaceId) {
    jdbc.update(
        "insert into chat_space_group(id,space_id,kind,name) values (?,?,'ROOT','Root'),(?,?,'TRASH','Trash')",
        nextId(),
        spaceId,
        nextId(),
        spaceId);
  }
}
