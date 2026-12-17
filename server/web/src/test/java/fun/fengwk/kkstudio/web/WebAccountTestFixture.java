package fun.fengwk.kkstudio.web;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

/** Test-only account fixture shared by PostgreSQL-backed web tests. */
public final class WebAccountTestFixture {
  public static final String ADMIN_USERNAME = "kkstudio";
  public static final String ADMIN_PASSWORD = "kkstudio";

  private WebAccountTestFixture() {}

  /** Returns the owner established by the web PostgreSQL fixture seed. */
  public static UUID adminUserId(JdbcTemplate jdbc) {
    return jdbc.queryForObject(
        "select id from studio_user where username = ?", UUID.class, ADMIN_USERNAME);
  }
}
