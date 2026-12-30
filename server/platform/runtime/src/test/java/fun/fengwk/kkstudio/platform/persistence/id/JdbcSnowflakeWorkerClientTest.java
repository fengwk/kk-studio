package fun.fengwk.kkstudio.platform.persistence.id;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import fun.fengwk.kkstudio.platform.persistence.id.JdbcSnowflakeWorkerClient.Window;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

@Testcontainers
class JdbcSnowflakeWorkerClientTest {
  @Container
  private static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

  private DriverManagerDataSource dataSource;
  private JdbcTemplate jdbc;
  private JdbcSnowflakeWorkerClient client;

  @BeforeEach
  void reset() {
    dataSource =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    jdbc = new JdbcTemplate(dataSource);
    jdbc.execute("DROP TABLE IF EXISTS snowflake_id_worker");
    jdbc.execute(
        """
        CREATE TABLE snowflake_id_worker (
            worker_id smallint PRIMARY KEY CHECK (worker_id BETWEEN 0 AND 255),
            owner_token uuid,
            until_ms bigint NOT NULL DEFAULT 0 CHECK (until_ms >= 0),
            created_at timestamptz(3) NOT NULL DEFAULT current_timestamp,
            updated_at timestamptz(3) NOT NULL DEFAULT current_timestamp
        )
        """);
    client = new JdbcSnowflakeWorkerClient(dataSource);
  }

  @Test
  void contendersOnIndependentConnectionsGetOnlyDistinctCommittedSlots() throws Exception {
    jdbc.update("INSERT INTO snowflake_id_worker(worker_id) SELECT generate_series(0, 3)");
    Set<Integer> ids = new HashSet<>();
    try (var pool = Executors.newFixedThreadPool(12)) {
      var ready = new CountDownLatch(12);
      var go = new CountDownLatch(1);
      var claims = new ArrayList<Future<Window>>();
      for (int i = 0; i < 12; i++) {
        claims.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  assertTrue(go.await(10, TimeUnit.SECONDS));
                  return client.claim();
                }));
      }
      try {
        assertTrue(ready.await(10, TimeUnit.SECONDS));
      } finally {
        go.countDown();
      }
      for (var claim : claims) {
        Window window = claim.get(10, TimeUnit.SECONDS);
        if (window != null) {
          assertTrue(ids.add(window.workerId()));
          assertEquals(
              1,
              jdbc.queryForObject(
                  """
              SELECT count(*) FROM snowflake_id_worker
              WHERE worker_id = ? AND owner_token = ? AND until_ms = ?
              """,
                  Integer.class,
                  window.workerId(),
                  window.ownerToken(),
                  window.untilMs()));
        }
      }
    }
    assertEquals(Set.of(0, 1, 2, 3), ids);
    assertThrows(IllegalStateException.class, () -> SnowflakeIdGenerator.start(dataSource));
  }

  @Test
  void lockedCandidateIsSkippedAndShutdownDoesNotReleaseAnyWindow() throws Exception {
    jdbc.update("INSERT INTO snowflake_id_worker(worker_id) VALUES (0), (1)");
    try (var connection = dataSource.getConnection();
        var statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      statement
          .executeQuery("SELECT * FROM snowflake_id_worker WHERE worker_id = 0 FOR UPDATE")
          .close();
      try (var generator = SnowflakeIdGenerator.start(dataSource)) {
        assertEquals(1, (generator.nextId() >>> 9) & 255);
      }
      assertNull(client.claim());
      connection.rollback();
      assertEquals(0, client.claim().workerId());
    }
  }

  @Test
  void renewedWindowSurvivesStopAndPausedOwnerCannotOverlapActualSuccessor() throws Exception {
    jdbc.update("INSERT INTO snowflake_id_worker(worker_id) VALUES (0)");
    var nano = new AtomicLong();
    var wall = new AtomicLong();
    try (var old = new SnowflakeIdGenerator(client, nano::get, wall::get)) {
      old.refresh();
      long firstId = old.nextId();
      Window initial = storedWindow();
      awaitDatabaseTime(initial.startMs() + 1);
      old.refresh();
      Window renewed = storedWindow();
      assertEquals(initial.ownerToken(), renewed.ownerToken());
      assertTrue(renewed.untilMs() > initial.untilMs());
      assertNull(client.renew(initial));
      assertNull(client.claim());
      long lastId = old.nextId();
      assertTrue(lastId > firstId);
      awaitDatabaseTime(renewed.untilMs());
      wall.addAndGet(
          45_000); // Simulate a suspended process, even if its nano clock did not advance.
      assertThrows(IllegalStateException.class, old::nextId);
      try (var successor = SnowflakeIdGenerator.start(dataSource)) {
        Window replacement = storedWindow();
        assertNotEquals(renewed.ownerToken(), replacement.ownerToken());
        assertTrue(replacement.startMs() >= renewed.untilMs());
        assertNull(client.renew(renewed));
        assertThrows(IllegalStateException.class, old::nextId);
        assertTrue((successor.nextId() >>> 17) > (lastId >>> 17));
      }
      assertNull(client.claim());
    }
  }

  private Window storedWindow() {
    return jdbc.queryForObject(
        "SELECT worker_id, owner_token, until_ms FROM snowflake_id_worker",
        (row, index) ->
            new Window(
                row.getInt(1),
                row.getObject(2, UUID.class),
                row.getLong(3) - JdbcSnowflakeWorkerClient.WINDOW_MS,
                row.getLong(3)));
  }

  private void awaitDatabaseTime(long boundary) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(50);
    while (true) {
      Long time =
          jdbc.queryForObject(
              "SELECT floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint", Long.class);
      assertNotNull(time);
      if (time >= boundary) {
        return;
      }
      assertTrue(
          System.nanoTime() - deadline < 0, "database clock did not reach the expected boundary");
      Thread.sleep(Math.min(boundary - time, 45_000));
    }
  }
}
