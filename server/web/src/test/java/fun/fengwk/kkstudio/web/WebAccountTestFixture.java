package fun.fengwk.kkstudio.web;

import org.springframework.jdbc.core.JdbcTemplate;

/** Test-only account fixture shared by PostgreSQL-backed web tests. */
public final class WebAccountTestFixture {
  public static final String ADMIN_USERNAME = "kkstudio";
  public static final String ADMIN_PASSWORD = "kkstudio";

  private WebAccountTestFixture() {}

  /** Returns the owner established by the web PostgreSQL fixture seed. */
  public static Long adminUserId(JdbcTemplate jdbc) {
    return jdbc.queryForObject(
        "select id from user_account where username = ?", Long.class, ADMIN_USERNAME);
  }
}
