package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T4;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T5;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.inTransaction;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;

import javax.sql.DataSource;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

class PostgresqlWorkNotificationTest {

  private static final String WORK_CHANNEL = "durable_work";

  private HarnessStore store;
  private DataSource dataSource;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    dataSource = PostgresqlHarnessStoreFixture.dataSource();
  }

  @Test
  void workMutationsPublishOnlyCommittedAvailabilityHints() throws Exception {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());

    try (Connection connection = dataSource.getConnection();
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(true);
      PGConnection notifications = connection.unwrap(PGConnection.class);
      statement.execute("LISTEN " + WORK_CHANNEL);

      assertThrows(
          IllegalStateException.class,
          () ->
              store.transaction(
                  tx -> {
                    tx.threads().lock(baseline.threadId()).orElseThrow();
                    tx.work().request(target);
                    throw new IllegalStateException("rollback");
                  }));
      assertNoNotification(notifications);
      assertTrue(store.transaction(tx -> tx.work().find(target)).isEmpty());

      requestWork(baseline.threadId(), target, T0);
      assertNotification(notifications);

      ClaimedWork first =
          store
              .transaction(
                  tx ->
                      tx.work()
                          .claimNext(
                              WorkTargetType.THREAD,
                              UUID.randomUUID(),
                              Duration.between(T1, T5),
                              null))
              .orElseThrow();
      assertNoNotification(notifications);
      inTransaction(store, tx -> tx.work().renew(first, Duration.ofSeconds(5)));
      assertNoNotification(notifications);

      requestWork(baseline.threadId(), target, T1);
      assertNotification(notifications);
      assertTrue(store.transaction(tx -> tx.work().complete(first)).isPresent());
      assertNotification(notifications);

      ClaimedWork second =
          store
              .transaction(
                  tx ->
                      tx.work()
                          .claimNext(
                              WorkTargetType.THREAD,
                              UUID.randomUUID(),
                              Duration.between(T2, T5),
                              null))
              .orElseThrow();
      assertNoNotification(notifications);
      inTransaction(store, tx -> tx.work().reschedule(second, Duration.ZERO));
      assertNotification(notifications);

      ClaimedWork third =
          store
              .transaction(
                  tx ->
                      tx.work()
                          .claimNext(
                              WorkTargetType.THREAD,
                              UUID.randomUUID(),
                              Duration.ofSeconds(60),
                              null))
              .orElseThrow();
      assertNoNotification(notifications);
      assertTrue(store.transaction(tx -> tx.work().complete(third)).isEmpty());
      assertNoNotification(notifications);

      requestWork(baseline.threadId(), target, T4);
      assertNotification(notifications);
      boolean deleted =
          store.transaction(
              tx -> {
                tx.threads().lock(baseline.threadId()).orElseThrow();
                return tx.work().delete(target);
              });
      assertTrue(deleted);
      assertNoNotification(notifications);
    }
  }

  @Test
  void caughtNotifyFailureStillFailsAndRollsBackEveryAvailabilityMutation() {
    assertCaughtNotifyFailureRollsBackRequest();
    assertCaughtNotifyFailureRollsBackReschedule();
    assertCaughtNotifyFailureRollsBackStaleCompletion();
  }

  private void requestWork(UUID threadId, WorkTarget target, Instant requestedAt) {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(threadId).orElseThrow();
          tx.work().request(target);
        });
  }

  private static void assertCaughtNotifyFailureRollsBackRequest() {
    HarnessStore durable = PostgresqlHarnessStoreFixture.resetAndCreate();
    Baseline baseline = seedThreadBaseline(durable);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    HarnessStore failing = notifyFailingStore();
    AtomicReference<DataAccessException> caught = new AtomicReference<>();

    DataAccessException thrown =
        assertThrows(
            DataAccessException.class,
            () ->
                failing.transaction(
                    tx -> {
                      tx.threads().lock(baseline.threadId()).orElseThrow();
                      try {
                        tx.work().request(target);
                      } catch (DataAccessException error) {
                        caught.set(error);
                      }
                      return null;
                    }));

    assertSame(caught.get(), thrown);
    assertTrue(durable.transaction(tx -> tx.work().find(target)).isEmpty());
  }

  private static void assertCaughtNotifyFailureRollsBackReschedule() {
    HarnessStore durable = PostgresqlHarnessStoreFixture.resetAndCreate();
    Baseline baseline = seedThreadBaseline(durable);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    inTransaction(
        durable,
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.work().request(target);
        });
    ClaimedWork claim =
        durable
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(60), null))
            .orElseThrow();
    Work beforeFailure = durable.transaction(tx -> tx.work().find(target)).orElseThrow();
    HarnessStore failing = notifyFailingStore();
    AtomicReference<DataAccessException> caught = new AtomicReference<>();

    DataAccessException thrown =
        assertThrows(
            DataAccessException.class,
            () ->
                failing.transaction(
                    tx -> {
                      try {
                        // Only immediately due reschedules publish a wake hint.
                        tx.work().reschedule(claim, Duration.ZERO);
                      } catch (DataAccessException error) {
                        caught.set(error);
                      }
                      return null;
                    }));

    assertSame(caught.get(), thrown);
    assertEquals(beforeFailure, durable.transaction(tx -> tx.work().find(target)).orElseThrow());
  }

  private static void assertCaughtNotifyFailureRollsBackStaleCompletion() {
    HarnessStore durable = PostgresqlHarnessStoreFixture.resetAndCreate();
    Baseline baseline = seedThreadBaseline(durable);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    inTransaction(
        durable,
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.work().request(target);
        });
    ClaimedWork claim =
        durable
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(60), null))
            .orElseThrow();
    inTransaction(
        durable,
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.work().request(target);
        });
    Work beforeFailure = durable.transaction(tx -> tx.work().find(target)).orElseThrow();
    HarnessStore failing = notifyFailingStore();
    AtomicReference<DataAccessException> caught = new AtomicReference<>();

    DataAccessException thrown =
        assertThrows(
            DataAccessException.class,
            () ->
                failing.transaction(
                    tx -> {
                      try {
                        tx.work().complete(claim);
                      } catch (DataAccessException error) {
                        caught.set(error);
                      }
                      return null;
                    }));

    assertSame(caught.get(), thrown);
    assertEquals(beforeFailure, durable.transaction(tx -> tx.work().find(target)).orElseThrow());
  }

  private static HarnessStore notifyFailingStore() {
    DataSource dataSource = PostgresqlHarnessStoreFixture.dataSource();
    DataAccessException failure =
        new DataAccessResourceFailureException("injected notification publish failure");
    NotificationBus notificationBus =
        new NotificationBus() {
          @Override
          public void publish(String topic, String payload) {
            throw failure;
          }

          @Override
          public void publishAll(String topic, List<String> payloads) {
            throw failure;
          }

          @Override
          public void subscribe(String topic, Consumer<String> onMessage, Runnable onResync) {
            throw new UnsupportedOperationException();
          }
        };
    return new PostgresqlBuiltinHarnessStore(
        dataSource,
        new DataSourceTransactionManager(dataSource),
        PostgresqlHarnessStoreFixture.idGenerator(),
        notificationBus);
  }

  private static void assertNotification(PGConnection connection) throws Exception {
    PGNotification[] notifications = connection.getNotifications(5_000);
    assertNotNull(notifications);
    assertTrue(notifications.length > 0);
    assertEquals(WORK_CHANNEL, notifications[0].getName());
    drainNotifications(connection);
  }

  private static void assertNoNotification(PGConnection connection) throws Exception {
    PGNotification[] notifications = connection.getNotifications(200);
    assertTrue(notifications == null || notifications.length == 0);
  }

  private static void drainNotifications(PGConnection connection) throws Exception {
    while (true) {
      PGNotification[] notifications = connection.getNotifications(1);
      if (notifications == null || notifications.length == 0) {
        return;
      }
    }
  }
}
