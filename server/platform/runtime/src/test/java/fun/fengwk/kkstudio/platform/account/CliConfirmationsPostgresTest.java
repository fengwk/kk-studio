package fun.fengwk.kkstudio.platform.account;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.CliConfirmations.Action;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

class CliConfirmationsPostgresTest extends PostgresSchemaSupport {
  private final DriverManagerDataSource data =
      new DriverManagerDataSource(
          POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
  private final TransactionTemplate tx = new TransactionTemplate(new JdbcTransactionManager(data));
  private final JdbcClient jdbc = JdbcClient.create(data);
  private final CliConfirmations confirmations = new CliConfirmations(jdbc);
  private final Action action =
      new Action(1L, 2L, "thread.delete", 3L, "team/main", null, null, true);

  @BeforeEach
  void prepare() throws SQLException {
    try (var c = newConnection()) {
      resetDatabase(c);
      applyBaseline(c);
    }
    jdbc.sql(
            "insert into user_account(id,username,password_hash,role) values (1,'alice','fixture','USER'),(2,'bob','fixture','USER')")
        .update();
  }

  @Test
  void onlyTheInitiatorCanConfirmAndConsumptionIsAtomicWithTheWrite() {
    var pending = confirmations.request(action);
    var id = UUID.fromString(pending.requestId());
    assertThrows(DomainException.class, () -> confirmations.inspect(2L, id));
    assertThrows(DomainException.class, () -> confirmations.approve(2L, id, action.name()));
    assertThrows(DomainException.class, () -> confirmations.approve(1L, id, "main"));
    assertThrows(DomainException.class, () -> confirmations.consume(action, id.toString()));
    assertEquals(true, confirmations.inspect(1L, id).lastBranch());
    var token = confirmations.approve(1L, id, action.name());
    assertThrows(DomainException.class, () -> confirmations.approve(1L, id, action.name()));
    assertThrows(DomainException.class, () -> confirmations.inspect(1L, id));
    assertThrows(
        DomainException.class,
        () ->
            confirmations.consume(
                new Action(1L, 2L, "thread.delete", 3L, "team/main", null, null, false), token));
    assertThrows(
        DomainException.class,
        () ->
            confirmations.consume(
                new Action(1L, 4L, "thread.delete", 3L, "team/main", null, null, true), token));
    tx.executeWithoutResult(
        status -> {
          confirmations.consume(action, token);
          status.setRollbackOnly();
        });
    tx.executeWithoutResult(status -> confirmations.consume(action, token));
    assertThrows(DomainException.class, () -> confirmations.consume(action, token));
  }

  @Test
  void replacingTheRequestAndExpiryBothInvalidateApproval() {
    var transfer = new Action(1L, 2L, "space.transfer", 3L, "team", 4L, 2L, null);
    var first = confirmations.request(transfer);
    String token = confirmations.approve(1L, UUID.fromString(first.requestId()), "team");
    for (var changed :
        List.of(
            new Action(2L, 2L, "space.transfer", 3L, "team", 4L, 2L, null),
            new Action(1L, 2L, "space.delete", 3L, "team", 4L, 2L, null),
            new Action(1L, 2L, "space.transfer", 5L, "team", 4L, 2L, null),
            new Action(1L, 2L, "space.transfer", 3L, "Team", 4L, 2L, null),
            new Action(1L, 2L, "space.transfer", 3L, "team", 5L, 2L, null),
            new Action(1L, 2L, "space.transfer", 3L, "team", 4L, 6L, null))) {
      assertThrows(
          DomainException.class,
          () -> tx.executeWithoutResult(status -> confirmations.consume(changed, token)));
    }
    var second = confirmations.request(transfer);
    assertThrows(DomainException.class, () -> confirmations.consume(transfer, token));
    jdbc.sql(
            "update user_cli_confirmation set expires_at = current_timestamp - interval '1 second'")
        .update();
    assertThrows(
        DomainException.class,
        () -> confirmations.approve(1L, UUID.fromString(second.requestId()), "team"));
  }
}
