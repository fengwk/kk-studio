package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import fun.fengwk.kkstudio.chatspace.ChatSpaceCreations.Kind;
import fun.fengwk.kkstudio.chatspace.ChatSpaceCreations.Reservation;
import fun.fengwk.kkstudio.chatspace.ChatSpaceCreations.State;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

@Testcontainers
class ChatSpaceCreationsPostgresTest {
  @Container
  static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

  private static final String HASH = "a".repeat(64);
  private static JdbcClient jdbc;
  private static TransactionTemplate tx;
  private static ChatSpaceCreations creations;

  @BeforeAll
  static void setup() {
    var ds =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    Flyway.configure().dataSource(ds).load().migrate();
    jdbc = JdbcClient.create(ds);
    var manager = new JdbcTransactionManager(ds);
    tx = new TransactionTemplate(manager);
    creations =
        new ChatSpaceCreations(jdbc, manager, new AtomicLong(9007199254740993L)::getAndIncrement);
    jdbc.sql(
            "insert into studio_user(id,username,password_hash,role) values(1,'probe-owner','not-a-real-hash','USER')")
        .update();
    jdbc.sql(
            "insert into environment(id,owner_user_id,name,registration_token_hash,config) values(40,1,'dev',null,'{}')")
        .update();
    jdbc.sql("insert into chat_space(id,title) values(50,'space')").update();
    jdbc.sql("insert into chat_space_member(space_id,user_id,role) values(50,1,'OWNER')").update();
    jdbc.sql(
            "insert into chat_space_group(id,space_id,kind,name) values(65,50,'ROOT','root'),(66,50,'TRASH','trash')")
        .update();
  }

  private Reservation session(UUID key, String hash) {
    return tx.execute(status -> creations.reserve(50L, 1L, Kind.SESSION, 50L, key, hash, null));
  }

  @Test
  void concurrentFirstUseHasOnlyOneHostOwner() throws Exception {
    UUID key = new UUID(0, 1);
    var barrier = new CyclicBarrier(2);
    Callable<Boolean> contender =
        () -> {
          barrier.await(10, TimeUnit.SECONDS);
          try {
            var result = session(key, HASH);
            assertTrue(result.newlyReserved());
            assertNotNull(result.ownerToken());
            assertNotNull(result.leaseUntil());
            return true;
          } catch (DomainException e) {
            assertEquals("CREATION_IN_PROGRESS", e.reason());
            return false;
          }
        };
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(contender);
      var second = pool.submit(contender);
      assertNotEquals(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
    }
    assertEquals(
        1,
        jdbc.sql("select count(*) from chat_space_creation where request_key=?")
            .param(key)
            .query(Integer.class)
            .single());
  }

  @Test
  void lostResponseReplaysOriginalTargetUntilHiddenOrPermanentlyDeleted() {
    var key = new UUID(0, 2);
    var original = session(key, HASH);
    tx.executeWithoutResult(
        status -> {
          jdbc.sql("insert into harness_session(id,title,created_at) values(?,'accepted',now())")
              .param(original.sessionId())
              .update();
          jdbc.sql(
                  """
        insert into chat_space_session(space_id,group_id,position,session_id,created_by_user_id,environment_id,cwd,workspace_mode)
        values(50,65,0,?,1,40,null,'MANAGED')
        """)
              .param(original.sessionId())
              .update();
          creations.markAccepted(original);
        });
    var replay = session(key, HASH);
    assertEquals(State.ACCEPTED, replay.state());
    assertFalse(replay.newlyReserved());
    assertNull(replay.ownerToken());
    assertNull(replay.leaseUntil());
    assertEquals(original.sessionId(), replay.sessionId());
    assertEquals(original.threadId(), replay.threadId());
    assertEquals(
        "IDEMPOTENCY_KEY_REUSED",
        assertThrows(DomainException.class, () -> session(key, "b".repeat(64))).reason());
    jdbc.sql("update chat_space_session set group_id=66 where session_id=?")
        .param(original.sessionId())
        .update();
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(DomainException.class, () -> session(key, HASH)).code());
    assertEquals("ACCEPTED", state(original));
    tx.executeWithoutResult(
        status -> {
          creations.markDeleted(List.of(original.sessionId()));
          jdbc.sql("delete from chat_space_session where session_id=?")
              .param(original.sessionId())
              .update();
        });
    assertEquals("DELETED", state(original));
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(DomainException.class, () -> session(key, HASH)).code());
  }

  @Test
  void expiredOrReplacedOwnerCannotFinalizeOrReacquireUnknownWork() {
    for (int i = 3; i <= 4; i++) {
      var key = new UUID(0, i);
      var r = session(key, HASH);
      if (i == 3) {
        jdbc.sql(
                "update chat_space_creation set lease_until=clock_timestamp()-interval '1 second' where thread_id=?")
            .param(r.threadId())
            .update();
      } else {
        jdbc.sql("update chat_space_creation set owner_token=? where thread_id=?")
            .param(new UUID(0, 42))
            .param(r.threadId())
            .update();
      }
      assertEquals(
          "CREATION_LEASE_LOST",
          assertThrows(
                  DomainException.class,
                  () -> tx.executeWithoutResult(s -> creations.markAccepted(r)))
              .reason());
      assertEquals(
          "CREATION_LEASE_LOST",
          assertThrows(
                  DomainException.class,
                  () -> tx.executeWithoutResult(s -> creations.markAborted(r)))
              .reason());
      assertEquals(
          "CREATION_IN_PROGRESS",
          assertThrows(DomainException.class, () -> session(key, HASH)).reason());
      var pending = tx.execute(s -> creations.find(50L, 1L, Kind.SESSION, 50L, key));
      assertEquals(State.PREPARING, pending.state());
      assertEquals(r.threadId(), pending.threadId());
      assertNull(pending.ownerToken());
      assertFalse(pending.newlyReserved());
    }
  }

  @Test
  void terminalWritesRequireCallerTransactionAndRollBackWithIt() {
    var key = new UUID(0, 5);
    var r = session(key, HASH);
    assertThrows(IllegalTransactionStateException.class, () -> creations.markAccepted(r));
    assertThrows(IllegalTransactionStateException.class, () -> creations.markAborted(r));
    assertThrows(
        IllegalTransactionStateException.class,
        () -> creations.markDeleted(List.of(r.sessionId())));
    tx.executeWithoutResult(
        s -> {
          creations.markAccepted(r);
          s.setRollbackOnly();
        });
    assertEquals("PREPARING", state(r));
    tx.executeWithoutResult(s -> creations.markAborted(r));
    assertEquals(
        "CREATION_ABORTED", assertThrows(DomainException.class, () -> session(key, HASH)).reason());
  }

  @Test
  void branchAndScheduleUseIndependentScopesAndOnlyBranchesReuseSession() {
    var key = new UUID(0, 6);
    var branch = tx.execute(s -> creations.reserve(50L, 1L, Kind.BRANCH, 81L, key, HASH, 70L));
    var scheduled = tx.execute(s -> creations.reserve(50L, 1L, Kind.SCHEDULE, 81L, key, HASH, 70L));
    var fresh = tx.execute(s -> creations.reserve(50L, 1L, Kind.SCHEDULE, 82L, key, HASH, null));
    assertEquals(70L, branch.sessionId());
    assertEquals(70L, scheduled.sessionId());
    assertNotEquals(branch.threadId(), scheduled.threadId());
    assertNotEquals(70L, fresh.sessionId());
  }

  private String state(Reservation r) {
    return jdbc.sql("select state from chat_space_creation where thread_id=?")
        .param(r.threadId())
        .query(String.class)
        .single();
  }
}
