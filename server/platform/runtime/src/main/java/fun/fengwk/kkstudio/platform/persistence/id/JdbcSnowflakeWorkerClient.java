package fun.fengwk.kkstudio.platform.persistence.id;

import javax.sql.DataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

/** Reserves worker time windows on the deployment's single authoritative PostgreSQL writer. */
final class JdbcSnowflakeWorkerClient {
  static final int WINDOW_MS = 45_000;
  private static final String DATABASE_TIME =
      """
      WITH p AS MATERIALIZED (
          SELECT floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint AS t
      )
      """;
  private static final String CLAIM =
      DATABASE_TIME
          + """
      , candidate AS (
          SELECT w.worker_id FROM snowflake_id_worker w CROSS JOIN p
          WHERE w.until_ms <= p.t
          ORDER BY w.until_ms, w.worker_id
          LIMIT 1 FOR UPDATE OF w SKIP LOCKED
      )
      UPDATE snowflake_id_worker w
      SET owner_token = ?, until_ms = p.t + ?, updated_at = clock_timestamp()
      FROM candidate c CROSS JOIN p
      WHERE w.worker_id = c.worker_id AND w.until_ms <= p.t
      RETURNING w.worker_id, p.t, w.until_ms
      """;
  private static final String RENEW =
      DATABASE_TIME
          + """
      UPDATE snowflake_id_worker w
      SET until_ms = p.t + ?, updated_at = clock_timestamp()
      FROM p
      WHERE w.worker_id = ? AND w.owner_token = ? AND w.until_ms = ?
        AND w.until_ms > p.t AND p.t + ? > w.until_ms
      RETURNING w.worker_id, p.t, w.until_ms
      """;

  private final DataSource dataSource;

  JdbcSnowflakeWorkerClient(DataSource dataSource) {
    this.dataSource = dataSource;
  }

  Window claim() throws SQLException {
    return reserve(UUID.randomUUID(), null);
  }

  Window renew(Window old) throws SQLException {
    return reserve(old.ownerToken(), old);
  }

  private Window reserve(UUID token, Window old) throws SQLException {
    // Do not participate in a caller's transaction: only committed windows can be published.
    try (Connection connection = dataSource.getConnection()) {
      connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
      connection.setAutoCommit(false);
      try {
        try (Statement settings = connection.createStatement()) {
          settings.execute("SET LOCAL synchronous_commit = on");
          settings.execute("SET LOCAL statement_timeout = '5s'");
        }
        Window window;
        try (PreparedStatement statement =
            connection.prepareStatement(old == null ? CLAIM : RENEW)) {
          if (old == null) {
            statement.setObject(1, token);
            statement.setInt(2, WINDOW_MS);
          } else {
            statement.setInt(1, WINDOW_MS);
            statement.setInt(2, old.workerId());
            statement.setObject(3, token);
            statement.setLong(4, old.untilMs());
            statement.setInt(5, WINDOW_MS);
          }
          try (ResultSet rows = statement.executeQuery()) {
            window =
                rows.next()
                    ? new Window(rows.getInt(1), token, rows.getLong(2), rows.getLong(3))
                    : null;
          }
        }
        connection.commit();
        return window;
      } catch (SQLException e) {
        try {
          connection.rollback();
        } catch (SQLException rollbackFailure) {
          e.addSuppressed(rollbackFailure);
        }
        throw e;
      }
    }
  }

  record Window(int workerId, UUID ownerToken, long startMs, long untilMs) {}
}
