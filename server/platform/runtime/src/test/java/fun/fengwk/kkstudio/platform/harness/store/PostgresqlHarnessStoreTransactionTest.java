package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.session;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class PostgresqlHarnessStoreTransactionTest {

  private HarnessStore store;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
  }

  @Test
  void commitsChangesAndMakesThemVisibleToLaterTransactions() {
    store.transaction(
        tx -> {
          tx.sessions().insert(session(id(1L)));
          return null;
        });
    assertTrue(store.<Boolean>transaction(tx -> tx.sessions().find(id(1L)).isPresent()));
  }

  @Test
  void returnsNullWhenCallbackReturnsNull() {
    assertNull(store.transaction(tx -> null));
  }

  @Test
  void rollsBackOnRuntimeExceptionAndRethrowsTheSameInstance() {
    RuntimeException failure = new IllegalStateException("boom");
    RuntimeException thrown =
        assertThrows(
            RuntimeException.class,
            () ->
                store.transaction(
                    tx -> {
                      tx.sessions().insert(session(id(1L)));
                      throw failure;
                    }));
    assertSame(failure, thrown);
    assertTrue(store.<Boolean>transaction(tx -> tx.sessions().find(id(1L)).isEmpty()));
  }

  @Test
  void rollsBackOnErrorAndRethrowsTheSameInstance() {
    Error failure = new AssertionError("boom");
    Error thrown =
        assertThrows(
            Error.class,
            () ->
                store.transaction(
                    tx -> {
                      tx.sessions().insert(session(id(1L)));
                      throw failure;
                    }));
    assertSame(failure, thrown);
    assertTrue(store.<Boolean>transaction(tx -> tx.sessions().find(id(1L)).isEmpty()));
  }

  @Test
  void callbackDataIntegrityExceptionIsRethrownAsTheSameInstance() {
    DataIntegrityViolationException failure =
        new DataIntegrityViolationException("callback failure");
    DataIntegrityViolationException thrown =
        assertThrows(
            DataIntegrityViolationException.class,
            () ->
                store.transaction(
                    tx -> {
                      tx.sessions().insert(session(id(1L)));
                      throw failure;
                    }));
    assertSame(failure, thrown);
    assertTrue(store.<Boolean>transaction(tx -> tx.sessions().find(id(1L)).isEmpty()));
  }

  @Test
  void nextIdDelegatesToTheInjectedGeneratorAndGapsSurviveRollback() {
    assertEquals(id(1L), store.transaction(HarnessStore.Transaction::nextId));
    assertThrows(
        RuntimeException.class,
        () ->
            store.transaction(
                tx -> {
                  assertEquals(id(2L), tx.nextId());
                  throw new IllegalStateException("boom");
                }));
    assertEquals(id(3L), store.transaction(HarnessStore.Transaction::nextId));
    assertEquals(4L, store.nextId());
  }

  @Test
  void generatorFailurePropagatesInsideAndOutsideTransactions() {
    IllegalStateException failure = new IllegalStateException("generator unavailable");
    PostgresqlHarnessStore failingStore =
        new PostgresqlBuiltinHarnessStore(
            PostgresqlHarnessStoreFixture.dataSource(),
            new DataSourceTransactionManager(PostgresqlHarnessStoreFixture.dataSource()),
            () -> {
              throw failure;
            },
            PostgresqlHarnessStoreFixture.notificationBus(
                PostgresqlHarnessStoreFixture.dataSource()));
    assertSame(
        failure,
        assertThrows(
            IllegalStateException.class,
            () -> failingStore.transaction(HarnessStore.Transaction::nextId)));
    assertSame(failure, assertThrows(IllegalStateException.class, failingStore::nextId));
  }

  @Test
  void transactionHandleIsRejectedAfterCommit() {
    HarnessStore.Transaction escaped = store.transaction(tx -> tx);
    assertThrows(IllegalStateException.class, escaped::nextId);
    assertThrows(IllegalStateException.class, () -> escaped.sessions().insert(session(id(1L))));
    assertThrows(IllegalStateException.class, () -> escaped.sessions().find(id(1L)));
    assertThrows(IllegalStateException.class, () -> escaped.entries().loadPath(id(1L)));
    assertThrows(
        IllegalStateException.class, () -> escaped.entries().loadPageBySession(id(1L), null, 1000));
  }

  @Test
  void transactionHandleIsRejectedAfterRollback() {
    HarnessStore.Transaction[] escaped = new HarnessStore.Transaction[1];
    assertThrows(
        RuntimeException.class,
        () ->
            store.transaction(
                tx -> {
                  escaped[0] = tx;
                  throw new IllegalStateException("boom");
                }));
    assertThrows(IllegalStateException.class, escaped[0]::nextId);
    assertThrows(IllegalStateException.class, () -> escaped[0].sessions().find(id(1L)));
  }

  @Test
  void transactionHandleRejectsCrossThreadUseWhileCallbackIsActive() {
    try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
      store.transaction(
          tx -> {
            IllegalStateException thrown =
                CompletableFuture.supplyAsync(
                        () ->
                            assertThrows(
                                IllegalStateException.class,
                                () -> tx.sessions().insert(session(id(1L)))),
                        executor)
                    .join();
            assertEquals(
                "transaction handle may only be used by its owner thread", thrown.getMessage());
            return null;
          });
    }
    assertTrue(store.<Boolean>transaction(tx -> tx.sessions().find(id(1L)).isEmpty()));
  }

  @Test
  void nestedTransactionIsRejectedAndTheOuterTransactionRollsBack() {
    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class,
            () ->
                store.transaction(
                    tx -> {
                      tx.sessions().insert(session(id(1L)));
                      store.transaction(inner -> null);
                      return null;
                    }));
    assertEquals("nested transactions are not supported", thrown.getMessage());
    assertTrue(store.<Boolean>transaction(tx -> tx.sessions().find(id(1L)).isEmpty()));
  }

  @Test
  void rejectsNullCallback() {
    assertThrows(NullPointerException.class, () -> store.transaction(null));
  }

  @Test
  void integrityViolationsUseTheStoreContractExceptionAndRollback() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                store.transaction(
                    tx -> {
                      tx.sessions().insert(session(id(1L)));
                      tx.sessions().insert(session(id(1L)));
                      return null;
                    }));
    assertTrue(thrown.getMessage().contains("integrity constraint"));
    assertTrue(store.<Boolean>transaction(tx -> tx.sessions().find(id(1L)).isEmpty()));
  }

  @Test
  void caughtIntegrityViolationStillFailsAndRollsBackTheTransaction() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                store.transaction(
                    tx -> {
                      tx.sessions().insert(session(id(1L)));
                      try {
                        tx.sessions().insert(session(id(1L)));
                      } catch (IllegalArgumentException ignored) {
                        // PostgreSQL 已中止该事务：正常返回不再合法。
                      }
                      return "must not commit";
                    }));
    assertTrue(thrown.getMessage().contains("integrity constraint"));
    assertTrue(store.<Boolean>transaction(tx -> tx.sessions().find(id(1L)).isEmpty()));
  }

  @Test
  void caughtAdapterDataAccessFailureStillFailsAndRollsBackTheTransaction() {
    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    jdbc.execute("alter table harness_entry rename to harness_entry_unavailable");
    AtomicReference<DataAccessException> caught = new AtomicReference<>();

    DataAccessException thrown =
        assertThrows(
            DataAccessException.class,
            () ->
                store.transaction(
                    tx -> {
                      tx.sessions().insert(session(id(1L)));
                      try {
                        tx.entries().find(id(1L));
                      } catch (DataAccessException failure) {
                        caught.set(failure);
                      }
                      return "must not commit";
                    }));

    assertSame(caught.get(), thrown);
    assertTrue(store.<Boolean>transaction(tx -> tx.sessions().find(id(1L)).isEmpty()));
  }

  @Test
  void caughtBuiltinDatabaseFailurePoisonsTheSharedTransaction() {
    // Driver 视图上的数据库故障即使被捕获，也必须回滚同一事务中的通用状态。
    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    jdbc.execute("alter table builtin_model_invocation rename to builtin_model_unavailable");
    AtomicReference<DataAccessException> caught = new AtomicReference<>();

    DataAccessException thrown =
        assertThrows(
            DataAccessException.class,
            () ->
                store.transaction(
                    tx -> {
                      tx.sessions().insert(session(id(1L)));
                      try {
                        tx.driverStorage(BuiltinExecution.DRIVER, BuiltinStore.class)
                            .findModelInvocation(id(2L));
                      } catch (DataAccessException failure) {
                        caught.set(failure);
                      }
                      return null;
                    }));

    assertSame(caught.get(), thrown);
    assertTrue(store.<Boolean>transaction(tx -> tx.sessions().find(id(1L)).isEmpty()));
  }

  @Test
  void storeJoinsAnOuterSpringTransactionAndRollsBackWithIt() {
    TransactionTemplate outer = outerTemplate();

    assertThrows(
        IllegalStateException.class,
        () ->
            outer.execute(
                status -> {
                  store.transaction(
                      tx -> {
                        tx.sessions().insert(session(id(1L)));
                        return null;
                      });
                  store.transaction(
                      tx -> {
                        tx.sessions().insert(session(id(2L)));
                        return null;
                      });
                  throw new IllegalStateException("rollback outer");
                }));

    assertFalse(store.<Boolean>transaction(tx -> tx.sessions().find(id(1L)).isPresent()));
    assertFalse(store.<Boolean>transaction(tx -> tx.sessions().find(id(2L)).isPresent()));
  }

  /** 测试意图：无外层事务时，afterCommit 在本 store transaction 提交成功后、返回前执行恰一次，且提交状态在动作内已可见。 */
  @Test
  void afterCommitRunsAfterTheCommitWhenThereIsNoOuterTransaction() {
    List<String> events = new ArrayList<>();

    store.transaction(
        tx -> {
          tx.sessions().insert(session(id(1L)));
          store.afterCommit(
              () -> {
                // 动作执行时本事务已提交：新事务必须能看到刚插入的 Session。
                assertTrue(
                    store.<Boolean>transaction(inner -> inner.sessions().find(id(1L)).isPresent()));
                events.add("after-commit");
              });
          events.add("callback");
          return null;
        });

    assertEquals(List.of("callback", "after-commit"), events);
  }

  /**
   * 测试意图：加入外层 Spring 事务时，afterCommit 只在物理 commit 时执行——外层 lambda 返回前不执行（提交前绝无副作用）， execute
   * 返回后每个登记动作恰执行一次。
   */
  @Test
  void afterCommitWaitsForTheOuterSpringTransactionCommit() {
    TransactionTemplate outer = outerTemplate();
    AtomicInteger executions = new AtomicInteger();

    outer.execute(
        status -> {
          store.transaction(
              tx -> {
                tx.sessions().insert(session(id(1L)));
                store.afterCommit(executions::incrementAndGet);
                store.afterCommit(executions::incrementAndGet);
                return null;
              });
          assertEquals(0, executions.get(), "outer transaction has not committed yet");
          return null;
        });

    assertEquals(2, executions.get(), "each registered action must run exactly once after commit");
  }

  /** 测试意图：外层 Spring 事务 rollback 时 afterCommit 一次都不执行，durable 写入也保持回滚，防范“DB 未提交、进程内已取消”的分裂。 */
  @Test
  void afterCommitDoesNotRunWhenTheOuterSpringTransactionRollsBack() {
    TransactionTemplate outer = outerTemplate();
    AtomicInteger executions = new AtomicInteger();

    assertThrows(
        IllegalStateException.class,
        () ->
            outer.execute(
                status -> {
                  store.transaction(
                      tx -> {
                        tx.sessions().insert(session(id(1L)));
                        store.afterCommit(executions::incrementAndGet);
                        return null;
                      });
                  throw new IllegalStateException("rollback outer");
                }));

    assertEquals(0, executions.get(), "rolled back outer transaction must not run afterCommit");
    assertFalse(store.<Boolean>transaction(tx -> tx.sessions().find(id(1L)).isPresent()));
  }

  private static TransactionTemplate outerTemplate() {
    return new TransactionTemplate(
        new DataSourceTransactionManager(PostgresqlHarnessStoreFixture.dataSource()));
  }

  @Test
  void independentThreadsCanRunTransactionsConcurrently() throws Exception {
    CountDownLatch bothInside = new CountDownLatch(2);
    CountDownLatch release = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<Void> first =
          executor.submit(
              () ->
                  store.transaction(
                      tx -> {
                        tx.sessions().insert(session(id(1L)));
                        bothInside.countDown();
                        await(release);
                        return null;
                      }));
      Future<Void> second =
          executor.submit(
              () ->
                  store.transaction(
                      tx -> {
                        tx.sessions().insert(session(id(2L)));
                        bothInside.countDown();
                        await(release);
                        return null;
                      }));
      assertTrue(bothInside.await(10, TimeUnit.SECONDS));
      release.countDown();
      first.get(10, TimeUnit.SECONDS);
      second.get(10, TimeUnit.SECONDS);
    }
    assertTrue(store.<Boolean>transaction(tx -> tx.sessions().find(id(1L)).isPresent()));
    assertTrue(store.<Boolean>transaction(tx -> tx.sessions().find(id(2L)).isPresent()));
  }

  @Test
  void publicConstructorRejectsNullArguments() {
    DataSourceTransactionManager transactionManager =
        new DataSourceTransactionManager(PostgresqlHarnessStoreFixture.dataSource());
    assertThrows(
        NullPointerException.class,
        () ->
            new PostgresqlBuiltinHarnessStore(
                null,
                transactionManager,
                PostgresqlHarnessStoreFixture::nextFixtureId,
                PostgresqlHarnessStoreFixture.notificationBus(
                    PostgresqlHarnessStoreFixture.dataSource())));
    assertThrows(
        NullPointerException.class,
        () ->
            new PostgresqlBuiltinHarnessStore(
                PostgresqlHarnessStoreFixture.dataSource(),
                null,
                PostgresqlHarnessStoreFixture::nextFixtureId,
                PostgresqlHarnessStoreFixture.notificationBus(
                    PostgresqlHarnessStoreFixture.dataSource())));
    assertThrows(
        NullPointerException.class,
        () ->
            new PostgresqlBuiltinHarnessStore(
                PostgresqlHarnessStoreFixture.dataSource(),
                transactionManager,
                null,
                PostgresqlHarnessStoreFixture.notificationBus(
                    PostgresqlHarnessStoreFixture.dataSource())));
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("timed out waiting for concurrent transaction");
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(error);
    }
  }
}
