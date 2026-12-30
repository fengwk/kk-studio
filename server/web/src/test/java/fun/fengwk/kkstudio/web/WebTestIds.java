package fun.fengwk.kkstudio.web;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.concurrent.atomic.AtomicLong;

public final class WebTestIds {
  private static final AtomicLong IDS = new AtomicLong(9_007_199_254_750_000L);

  private WebTestIds() {}

  public static Long nextId() {
    return IDS.getAndIncrement();
  }

  public static void insertSpace(JdbcTemplate jdbc, Long spaceId, Long owner, String title) {
    jdbc.update(
        """
        with created as (
          insert into space(id, title, owner_user_id) values (?, ?, ?) returning id, owner_user_id
        )
        insert into space_member(space_id, user_id) select id, owner_user_id from created
        """,
        spaceId,
        title,
        owner);
  }
}
