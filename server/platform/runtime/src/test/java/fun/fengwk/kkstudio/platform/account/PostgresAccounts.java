package fun.fengwk.kkstudio.platform.account;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

public final class PostgresAccounts {
  private PostgresAccounts() {}

  public static void setEnabled(JdbcTemplate jdbc, Long id, boolean enabled) {
    var accounts = new StudioAccountRepository(JdbcClient.create(jdbc));
    var user = accounts.byId(id).orElseThrow();
    accounts.save(id, user.username(), null, user.role(), enabled);
  }
}
