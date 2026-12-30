package fun.fengwk.kkstudio.studio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Target;
import fun.fengwk.kkstudio.work.DurableWorkStore;

import java.util.Optional;
import java.util.UUID;

@Testcontainers
class ManagedWorkspaceCleanupPostgresTest {
  @Container
  static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

  private final EnvironmentHostQueries hosts = mock(EnvironmentHostQueries.class);
  private final HostWorkspace host = mock(HostWorkspace.class);
  private final HostStamp stamp = new HostStamp(EnvironmentId.of(9L), UUID.randomUUID());
  private final NotificationBus notifications = mock(NotificationBus.class);
  private SingleConnectionDataSource source;
  private JdbcClient jdbc;
  private TransactionTemplate tx;
  private DurableWorkStore work;
  private ManagedWorkspaceCleanup cleanup;
  private Long[] routes = {};

  @BeforeAll
  static void migrate() {
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .load()
        .migrate();
  }

  @BeforeEach
  void setup() {
    source =
        new SingleConnectionDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), true);
    jdbc = JdbcClient.create(source);
    var tm = new JdbcTransactionManager(source);
    tx = new TransactionTemplate(tm);
    work = new DurableWorkStore("WS_CLEANUP", jdbc, tm, notifications);
    cleanup = new ManagedWorkspaceCleanup(jdbc, tm, notifications, hosts, host, () -> routes);
    // Isolate Studio inputs on one connection; Work uses the migrated PostgreSQL table and public
    // API.
    jdbc.sql(
            "create temporary table space_session(session_id bigint primary key, environment_id bigint, workspace_mode text, cwd text)")
        .update();
    jdbc.sql(
            "create temporary table space_thread_workspace(session_id bigint, thread_id bigint primary key, cwd text)")
        .update();
    jdbc.sql(
            """
            create temporary table space_workspace_cleanup (
              thread_id bigint primary key check (thread_id > 0),
              session_id bigint not null check (session_id > 0),
              environment_id bigint not null check (environment_id > 0),
              cwd text not null check (btrim(cwd) <> ''),
              last_session boolean not null,
              created_at timestamptz(3) not null default current_timestamp)
            """)
        .update();
    jdbc.sql("insert into space_session values (5,9,'MANAGED',null)").update();
    jdbc.sql(
            "insert into space_thread_workspace values (5,11,'/ws/5/threads/11'),(5,12,'/ws/5/threads/12')")
        .update();
    when(hosts.ready(stamp.environmentId())).thenReturn(Optional.of(stamp));
  }

  @AfterEach
  void close() {
    work.delete(11L);
    work.delete(12L);
    source.destroy();
  }

  private void remove(long thread, boolean last) {
    tx.executeWithoutResult(
        status -> {
          cleanup.enqueue(9L, 5L, thread, last);
          jdbc.sql("delete from space_thread_workspace where thread_id=?").param(thread).update();
          if (last) {
            jdbc.sql("delete from space_session where session_id=5").update();
          }
        });
  }

  private int pending() {
    return jdbc.sql("select count(*) from space_workspace_cleanup").query(Integer.class).single();
  }

  @Test
  void registrationRequiresOwnedManagedPlacementAndRollsBackWithDeletion() {
    assertThrows(IllegalStateException.class, () -> cleanup.enqueue(9L, 5L, 11L, false));
    assertThrows(
        IllegalStateException.class,
        () -> tx.executeWithoutResult(s -> cleanup.enqueue(8L, 5L, 11L, false)));
    assertThrows(IllegalStateException.class, () -> remove(11L, true));
    tx.executeWithoutResult(
        s -> {
          remove(11L, false);
          assertTrue(work.find(11L).isPresent());
          s.setRollbackOnly();
        });
    jdbc.sql("update space_session set workspace_mode='EXISTING'").update();
    assertThrows(IllegalStateException.class, () -> remove(11L, false));
    assertEquals(0, pending());
    assertTrue(work.find(11L).isEmpty());
  }

  @Test
  void offlinePredecessorAndHostFailureKeepEvidenceUntilStampedSuccess() {
    remove(11L, false);
    remove(12L, true);
    var offlineNode =
        new ManagedWorkspaceCleanup(
            jdbc,
            new JdbcTransactionManager(source),
            notifications,
            hosts,
            host,
            UUID.randomUUID());
    assertTrue(offlineNode.claim().isEmpty());
    routes = new Long[] {8L};
    assertTrue(cleanup.claim().isEmpty());
    routes = new Long[] {9L};
    var first = cleanup.claim().orElseThrow();
    assertEquals(11L, first.targetId());
    cleanup.dispatch(cleanup.claim().orElseThrow());
    verifyNoInteractions(host);
    when(hosts.ready(stamp.environmentId())).thenReturn(Optional.empty());
    cleanup.dispatch(first);
    assertEquals(2, pending());
    assertTrue(cleanup.claim().isEmpty());
    var fresh = new HostStamp(stamp.environmentId(), UUID.randomUUID());
    when(hosts.ready(stamp.environmentId())).thenReturn(Optional.of(fresh));
    var target = new Target(fresh, 5L, 11L);
    doThrow(EnvironmentHostQueries.unavailable("retained"))
        .doAnswer(
            i -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              return null;
            })
        .when(host)
        .deleteManaged(target, false);
    work.request(11L, 9L);
    cleanup.dispatch(cleanup.claim().orElseThrow());
    assertEquals(2, pending());
    assertTrue(work.find(11L).isPresent());
    work.request(11L, 9L);
    cleanup.dispatch(cleanup.claim().orElseThrow());
    assertEquals(1, pending());
    assertTrue(work.find(11L).isEmpty());
    work.request(12L, 9L);
    cleanup.dispatch(cleanup.claim().orElseThrow());
    verify(host).deleteManaged(new Target(fresh, 5L, 12L), true);
    assertEquals(0, pending());
    assertTrue(work.find(12L).isEmpty());
  }

  @Test
  void returnedClaimCannotDispatchAfterReassignmentAndStampChangeCannotFinish() {
    routes = new Long[] {9L};
    remove(11L, false);
    var old = cleanup.claim().orElseThrow();
    cleanup.returnUnstarted(old);
    var replacement = cleanup.claim().orElseThrow();
    cleanup.dispatch(old);
    verifyNoInteractions(host);
    doThrow(EnvironmentHostQueries.stale("reconnected")).when(hosts).requireCurrent(stamp);
    cleanup.dispatch(replacement);
    verify(host).deleteManaged(new Target(stamp, 5L, 11L), false);
    assertEquals(1, pending());
    assertTrue(work.find(11L).isPresent());
  }

  @Test
  void sharedReferenceMissingProofAndStaleWakeDoNotComplete() {
    routes = new Long[] {9L};
    remove(11L, false);
    jdbc.sql("insert into space_session values (6,9,'EXISTING','/ws/5/threads/11/sub')").update();
    cleanup.dispatch(cleanup.claim().orElseThrow());
    verifyNoInteractions(host);
    jdbc.sql("delete from space_session where session_id=6").update();
    work.request(11L, 9L);
    doAnswer(
            i -> {
              work.request(11L, 9L);
              return null;
            })
        .when(host)
        .deleteManaged(new Target(stamp, 5L, 11L), false);
    cleanup.dispatch(cleanup.claim().orElseThrow());
    assertEquals(1, pending());
    jdbc.sql("delete from space_workspace_cleanup").update();
    cleanup.dispatch(cleanup.claim().orElseThrow());
    verify(host, times(1)).deleteManaged(any(), anyBoolean());
    assertTrue(work.find(11L).isPresent());
  }
}
