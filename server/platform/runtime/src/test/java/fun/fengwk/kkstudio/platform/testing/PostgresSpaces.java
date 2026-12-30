package fun.fengwk.kkstudio.platform.testing;

import org.springframework.jdbc.core.simple.JdbcClient;

public final class PostgresSpaces {
  private PostgresSpaces() {}

  /** Keep the deferred owner reference valid even when the fixture uses auto-commit. */
  public static void insert(JdbcClient jdbc, Long id, String title, Long owner) {
    jdbc.sql(
            """
            with created as (
              insert into space (id, title, owner_user_id) values (?, ?, ?)
              returning id, owner_user_id
            )
            insert into space_member (space_id, user_id) select id, owner_user_id from created
            """)
        .params(id, title, owner)
        .update();
  }
}
