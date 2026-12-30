package fun.fengwk.kkstudio.platform.environment;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.account.TestIds;

/** Small database fixture helpers shared by platform integration tests that seed environments. */
public final class EnvironmentTestFixtures {

  private EnvironmentTestFixtures() {}

  public static Long insertOwner(JdbcTemplate jdbc) {
    return insertOwner(JdbcClient.create(jdbc));
  }

  public static Long insertOwner(JdbcClient jdbc) {
    Long ownerId = TestIds.next();
    jdbc.sql(
            "insert into user_account (id, username, password_hash, role) values (?, ?, 'test', 'USER')")
        .params(ownerId, ownerId.toString())
        .update();
    return ownerId;
  }
}
