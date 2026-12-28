package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.modelInvocation;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupCooldowns;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** 真实 PostgreSQL 组冷却版本围栏、并发延长与跨 store 共享语义。 */
class PostgresqlGroupCooldownTest {

  private static final UUID OWNER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID GROUP_ID = UUID.fromString("00000000-0000-0000-0000-000000000003");
  private static final UUID MODEL_ID = UUID.fromString("00000000-0000-0000-0000-000000000004");
  private static final UUID MODEL2_ID = UUID.fromString("00000000-0000-0000-0000-000000000005");

  private HarnessStore store;

  /** 冷却按数据库事务时间判断：截止时间都相对测试开始时的数据库时间。 */
  private Instant now;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    seedCatalog();
    now = store.transaction(HarnessStore.Transaction::now);
  }

  /** 组配置版本更新并删除冷却后，旧版本 callback 不得复活或延长新配置冷却。 */
  @Test
  void staleCallbackCannotReviveCooldownAfterGroupVersionUpdate() {
    freeze("model", now.plusSeconds(30));
    assertTrue(cooling(store, "model"));

    // 模拟 catalog writer 的合法 group config 修改事务：升版本并清除旧冷却。
    execute(
        "update model set version = 1, updated_at = updated_at + interval '1 millisecond'"
            + " where owner_user_id = '00000000-0000-0000-0000-000000000001' and id = '00000000-0000-0000-0000-000000000003'",
        "delete from model_group_cooldown where group_model_id = '00000000-0000-0000-0000-000000000003'");

    freeze("model", now.plusSeconds(60));

    assertEquals(0, cooldownRows());
    assertFalse(cooling(store, "model"));
  }

  /** 并发旧 callback 必须等待 catalog writer 的 model 行锁；提交后看到新版本即放弃写入，且不死锁。 */
  @Test
  void concurrentStaleCallbackWaitsForCatalogWriterAndCannotWriteNewVersion() throws Exception {
    CountDownLatch updated = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch callbackDone = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<?> writer =
          executor.submit(
              () -> {
                try (Connection connection =
                    PostgresqlHarnessStoreFixture.dataSource().getConnection()) {
                  connection.setAutoCommit(false);
                  try (Statement statement = connection.createStatement()) {
                    statement.executeUpdate(
                        "update model set version = 1,"
                            + " updated_at = updated_at + interval '1 millisecond'"
                            + " where owner_user_id = '00000000-0000-0000-0000-000000000001' and id = '00000000-0000-0000-0000-000000000003'");
                    statement.executeUpdate(
                        "delete from model_group_cooldown where group_model_id = '00000000-0000-0000-0000-000000000003'");
                  }
                  updated.countDown();
                  if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("writer release timed out");
                  }
                  connection.commit();
                } catch (SQLException error) {
                  throw new IllegalStateException(error);
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  throw new IllegalStateException(interrupted);
                }
                return null;
              });
      assertTrue(updated.await(10, TimeUnit.SECONDS));
      Future<?> callback =
          executor.submit(
              () -> {
                freeze("model", now.plusSeconds(60));
                callbackDone.countDown();
                return null;
              });

      assertFalse(callbackDone.await(300, TimeUnit.MILLISECONDS));
      release.countDown();
      writer.get(10, TimeUnit.SECONDS);
      callback.get(10, TimeUnit.SECONDS);
    }
    assertEquals(0, cooldownRows());
  }

  /** 同一版本的并发失败只延长截止时间，较晚/较早写入竞争都不会缩短已有冷却。 */
  @Test
  void concurrentFailuresOnlyExtendCooldownDeadline() throws Exception {
    CountDownLatch start = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<?> shorter =
          executor.submit(
              () -> {
                start.await();
                freeze("model", now.plusSeconds(10));
                return null;
              });
      Future<?> longer =
          executor.submit(
              () -> {
                start.await();
                freeze("model", now.plusSeconds(30));
                return null;
              });
      start.countDown();
      shorter.get(10, TimeUnit.SECONDS);
      longer.get(10, TimeUnit.SECONDS);
    }
    assertEquals(now.plusSeconds(30), cooldownUntil());
  }

  /** 冷却存储在 PostgreSQL 而非进程内：新 store 实例读到同一冻结事实，已过截止时间不处于冷却状态。 */
  @Test
  void restartedStoreReadsSharedCooldown() {
    freeze("model", now.plusSeconds(30));
    freeze("model2", now.minusSeconds(1));
    HarnessStore restarted = PostgresqlHarnessStoreFixture.create();

    assertTrue(cooling(restarted, "model"));
    assertFalse(cooling(restarted, "model2"));
  }

  @Test
  void cooldownRejectsCrossOwnerGroupMembers() {
    UUID foreignModel = UUID.fromString("00000000-0000-0000-0000-000000000099");
    execute(
        "insert into studio_user (id, username, password_hash, role)"
            + " values ('00000000-0000-0000-0000-000000000098', 'other-cooldown-owner', 'test', 'USER')",
        "insert into provider (id, owner_user_id, name, kind)"
            + " values ('00000000-0000-0000-0000-000000000097', '00000000-0000-0000-0000-000000000098', 'other-provider', 'openai')",
        "insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id, config)"
            + " values ('"
            + foreignModel
            + "', '00000000-0000-0000-0000-000000000098', 'foreign-model', 'MODEL', '00000000-0000-0000-0000-000000000097', 'model', '{}'::jsonb)");
    String foreignMember = foreignModel.toString();
    boolean foreignCooling =
        store.transaction(tx -> cooldowns(tx).isCooling(groupIdentity(), 0L, foreignMember, "v1"));
    assertFalse(foreignCooling);
    assertThrows(
        IllegalStateException.class,
        () ->
            store.transaction(
                tx -> cooldowns(tx).lock(groupIdentity(), 0L, foreignMember, "v1").orElseThrow()));
  }

  /** 回滚事务不得留下组冷却，即使同一事务内已经能够读到它。 */
  @Test
  void cooldownRollsBackWithCallerTransaction() {
    assertThrows(
        IllegalStateException.class,
        () ->
            store.transaction(
                tx -> {
                  cooldowns(tx)
                      .lock(groupIdentity(), 0L, memberIdentity(MODEL_ID), "v1")
                      .orElseThrow()
                      .freeze(now.plusSeconds(30));
                  assertTrue(
                      cooldowns(tx).isCooling(groupIdentity(), 0L, memberIdentity(MODEL_ID), "v1"));
                  throw new IllegalStateException("rollback");
                }));
    assertEquals(0, cooldownRows());
  }

  /** 冷却、invocation 和 work 都经过同一物理事务，失败时共同回滚。 */
  @Test
  void cooldownInvocationAndWorkChangesRollbackTogether() {
    var turn = seedTurnBaseline(store);
    var modelId = id(100L);
    var target = new WorkTarget(BuiltinWorkType.MODEL, modelId);
    store.transaction(
        tx -> {
          tx.threads().lock(turn.threadId()).orElseThrow();
          builtin(tx)
              .insertModelInvocation(
                  modelInvocation(
                      modelId,
                      turn.threadId(),
                      turn.turnStartEntryId(),
                      turn.turnStartEntryId(),
                      ModelInvocationStatus.READY,
                      null,
                      T1));
          tx.work().request(target);
          return null;
        });
    var claim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            BuiltinWorkType.MODEL, UUID.randomUUID(), Duration.ofMinutes(1), null))
            .orElseThrow();
    var before = store.transaction(tx -> tx.work().find(target).orElseThrow());
    assertThrows(
        IllegalStateException.class,
        () ->
            store.transaction(
                tx -> {
                  var guard =
                      cooldowns(tx)
                          .lock(groupIdentity(), 0L, memberIdentity(MODEL_ID), "v1")
                          .orElseThrow();
                  tx.threads().lock(turn.threadId()).orElseThrow();
                  var model = builtin(tx).lockModelInvocation(modelId).orElseThrow();
                  tx.work().lockClaimed(claim).orElseThrow();
                  guard.freeze(tx.now().plusSeconds(30));
                  builtin(tx).updateModelInvocation(model.markRunning(tx.now()));
                  tx.work().reschedule(claim, Duration.ofSeconds(5));
                  throw new IllegalStateException("rollback");
                }));
    assertEquals(0, cooldownRows());
    assertEquals(before, store.transaction(tx -> tx.work().find(target).orElseThrow()));
    assertEquals(
        ModelInvocationStatus.READY,
        store.transaction(tx -> builtin(tx).findModelInvocation(modelId).orElseThrow().status()));
  }

  /** 调用方误吞冷却 SQL 异常也不能提交该事务内的其他写入。 */
  @Test
  void swallowedCooldownDatabaseFailurePoisonsTransaction() {
    var turn = seedTurnBaseline(store);
    var target = new WorkTarget(WorkTargetType.THREAD, turn.threadId());
    installCooldownFailureTrigger();
    try {
      var swallowed = new AtomicReference<DataAccessException>();
      var rejected =
          assertThrows(
              DataAccessException.class,
              () ->
                  store.transaction(
                      tx -> {
                        var guard =
                            cooldowns(tx)
                                .lock(groupIdentity(), 0L, memberIdentity(MODEL_ID), "v1")
                                .orElseThrow();
                        tx.threads().lock(turn.threadId()).orElseThrow();
                        tx.work().request(target);
                        try {
                          guard.freeze(tx.now().plusSeconds(30));
                        } catch (DataAccessException failure) {
                          swallowed.set(failure);
                        }
                        return null;
                      }));
      assertSame(
          swallowed.get(), rejected, "the transaction must rethrow the swallowed SQL failure");
    } finally {
      removeCooldownFailureTrigger();
    }
    assertTrue(store.transaction(tx -> tx.work().find(target)).isEmpty());
    assertEquals(0, cooldownRows());
  }

  private void freeze(String member, Instant until) {
    store.transaction(
        tx -> {
          cooldowns(tx)
              .lock(groupIdentity(), 0L, memberIdentity(memberId(member)), "v1")
              .ifPresent(guard -> guard.freeze(until));
          return null;
        });
  }

  private boolean cooling(HarnessStore target, String member) {
    return target.transaction(
        tx -> cooldowns(tx).isCooling(groupIdentity(), 0L, memberIdentity(memberId(member)), "v1"));
  }

  private static BuiltinStore builtin(HarnessStore.Transaction tx) {
    return tx.driverStorage(BuiltinExecution.DRIVER, BuiltinStore.class);
  }

  private static ModelGroupCooldowns cooldowns(HarnessStore.Transaction tx) {
    return tx.driverStorage(BuiltinExecution.DRIVER, ModelGroupCooldowns.class);
  }

  private static void installCooldownFailureTrigger() {
    execute(
        "create function fail_test_group_cooldown() returns trigger language plpgsql as $$"
            + " begin raise exception 'injected cooldown failure'; end $$",
        "create trigger fail_test_group_cooldown before insert or update on model_group_cooldown"
            + " for each row execute function fail_test_group_cooldown()");
  }

  private static void removeCooldownFailureTrigger() {
    execute(
        "drop trigger fail_test_group_cooldown on model_group_cooldown",
        "drop function fail_test_group_cooldown()");
  }

  private static String groupIdentity() {
    return GROUP_ID.toString();
  }

  private static String memberIdentity(UUID id) {
    return id.toString();
  }

  private static UUID memberId(String member) {
    return "model2".equals(member) ? MODEL2_ID : MODEL_ID;
  }

  private static int cooldownRows() {
    try (Connection connection = PostgresqlHarnessStoreFixture.dataSource().getConnection();
        Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery("select count(*) from model_group_cooldown")) {
      result.next();
      return result.getInt(1);
    } catch (SQLException error) {
      throw new IllegalStateException(error);
    }
  }

  private static Instant cooldownUntil() {
    try (Connection connection = PostgresqlHarnessStoreFixture.dataSource().getConnection();
        Statement statement = connection.createStatement();
        ResultSet result =
            statement.executeQuery(
                "select cooldown_until from model_group_cooldown"
                    + " where group_model_id = '00000000-0000-0000-0000-000000000003'"
                    + " and member_model_id = '00000000-0000-0000-0000-000000000004'")) {
      assertTrue(result.next());
      return result.getTimestamp(1).toInstant();
    } catch (SQLException error) {
      throw new IllegalStateException(error);
    }
  }

  private static void seedCatalog() {
    execute(
        "insert into studio_user (id, username, password_hash, role)"
            + " values ('00000000-0000-0000-0000-000000000001', 'cooldown-owner', 'test', 'USER')",
        "insert into provider (id, owner_user_id, name, kind)"
            + " values ('00000000-0000-0000-0000-000000000002', '00000000-0000-0000-0000-000000000001', 'provider', 'openai')",
        "insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id, config)"
            + " values ('00000000-0000-0000-0000-000000000004', '00000000-0000-0000-0000-000000000001', 'model', 'MODEL', '00000000-0000-0000-0000-000000000002', 'model', '{}'::jsonb)",
        "insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id, config)"
            + " values ('00000000-0000-0000-0000-000000000005', '00000000-0000-0000-0000-000000000001', 'model2', 'MODEL', '00000000-0000-0000-0000-000000000002', 'model2', '{}'::jsonb)",
        "insert into model (id, owner_user_id, name, kind, config)"
            + " values ('00000000-0000-0000-0000-000000000003', '00000000-0000-0000-0000-000000000001', 'group', 'GROUP', '{}'::jsonb)",
        "insert into model_group_member (group_model_id, position, owner_user_id, member_model_id, variant)"
            + " values ('00000000-0000-0000-0000-000000000003', 0, '00000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000004', 'v1')",
        "insert into model_group_member (group_model_id, position, owner_user_id, member_model_id, variant)"
            + " values ('00000000-0000-0000-0000-000000000003', 1, '00000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000005', 'v1')");
  }

  private static void execute(String... statements) {
    try (Connection connection = PostgresqlHarnessStoreFixture.dataSource().getConnection();
        Statement statement = connection.createStatement()) {
      for (String sql : statements) {
        statement.executeUpdate(sql);
      }
    } catch (SQLException error) {
      throw new IllegalStateException(error);
    }
  }
}
