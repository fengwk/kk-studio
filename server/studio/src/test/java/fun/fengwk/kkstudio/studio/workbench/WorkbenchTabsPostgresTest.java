package fun.fengwk.kkstudio.studio.workbench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

@Testcontainers
class WorkbenchTabsPostgresTest {
  @Container static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");
  private static final String PANE = "deed0000-0000-4000-8000-000000000001";
  private static final String BODY =
      """
      {"title":"t","layout":{"layout":{"paneId":"%1$s"},"bindings":{"%1$s":{"kind":"thread","threadId":"12"}}}}
      """
          .formatted(PANE);

  @Test
  void competingPatchesCommitOnlyOneValueAndOneNotification() throws Exception {
    var ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
    Flyway.configure().dataSource(ds).load().migrate();
    var db = JdbcClient.create(ds);
    db.sql(
            "insert into user_account(id,username,password_hash,role) values (3,'three','test','USER')")
        .update();
    var json = JsonMapper.builder().build();
    var bus =
        new PostgresNotificationBus(
            new JdbcTemplate(ds),
            Set.of(),
            () -> Duration.ofSeconds(1),
            () -> Duration.ofSeconds(1));
    var tabs =
        new WorkbenchTabs(
            db,
            new StudioUserLock(db),
            new TransactionTemplate(new JdbcTransactionManager(ds)),
            () -> 99L,
            json,
            bus);
    var original = tabs.create(3, json.readTree(BODY));
    var barrier = new CyclicBarrier(2);
    try (var listener = ds.getConnection();
        var statement = listener.createStatement();
        var pool = Executors.newFixedThreadPool(2)) {
      statement.execute("listen workbench_tabs_changed");
      var futures =
          List.of("left", "right").stream()
              .map(
                  title ->
                      pool.submit(
                          () -> {
                            barrier.await(5, TimeUnit.SECONDS);
                            try {
                              return tabs.patch(
                                  3,
                                  original.id(),
                                  json.createObjectNode()
                                      .put("title", title)
                                      .put("expectedVersion", "1"));
                            } catch (DomainException e) {
                              assertEquals(DomainErrorCode.VERSION_CONFLICT, e.code());
                              return null;
                            }
                          }))
              .toList();
      var left = futures.get(0).get(10, TimeUnit.SECONDS);
      var right = futures.get(1).get(10, TimeUnit.SECONDS);
      assertTrue((left == null) != (right == null));
      assertEquals(List.of(left == null ? right : left), tabs.list(3));
      assertEquals(original.layout(), tabs.list(3).getFirst().layout());
      statement.execute("select 1");
      var hints = listener.unwrap(PGConnection.class).getNotifications();
      assertEquals(1, hints.length);
      assertEquals("3", hints[0].getParameter());
    }
  }

  @Test
  void scopedCasAndAtomicReindex() {
    var ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
    Flyway.configure().dataSource(ds).load().migrate();
    var db = JdbcClient.create(ds);
    db.sql(
            "insert into user_account(id,username,password_hash,role) values (1,'one','test','USER'),(2,'two','test','USER')")
        .update();
    var bus = mock(NotificationBus.class);
    var json = JsonMapper.builder().build();
    var tabs =
        new WorkbenchTabs(
            db,
            new StudioUserLock(db),
            new TransactionTemplate(new JdbcTransactionManager(ds)),
            new AtomicLong()::incrementAndGet,
            json,
            bus);
    var a = tabs.create(1, json.readTree(BODY));
    var b = tabs.create(1, json.readTree(BODY));
    var c = tabs.create(1, json.readTree(BODY));
    assertTrue(tabs.list(2).isEmpty());
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(DomainException.class, () -> tabs.delete(2, a.id(), a.version())).code());
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class,
                () ->
                    tabs.patch(
                        2, b.id(), json.readTree("{\"expectedVersion\":\"1\",\"title\":null}")))
            .code());
    assertEquals(List.of(a, b, c), tabs.list(1));
    db.sql("update workbench_tab set updated_at='2000-01-01' where user_id=1").update();
    var moved =
        tabs.patch(
            1, c.id(), json.readTree("{\"expectedVersion\":\"1\",\"position\":0,\"title\":null}"));
    assertNull(moved.title());
    assertEquals(
        3,
        db.sql("select count(*) from workbench_tab where user_id=1 and updated_at>'2000-01-01'")
            .query(Integer.class)
            .single());
    assertEquals(List.of(c.id(), a.id(), b.id()), tabs.list(1).stream().map(TabDTO::id).toList());
    assertEquals(List.of("2", "2", "2"), tabs.list(1).stream().map(TabDTO::version).toList());
    assertEquals(
        DomainErrorCode.VERSION_CONFLICT,
        assertThrows(DomainException.class, () -> tabs.delete(1, a.id(), a.version())).code());
    tabs.delete(1, a.id(), "2");
    assertEquals(List.of(0, 1), tabs.list(1).stream().map(TabDTO::position).toList());
    assertEquals(List.of("2", "3"), tabs.list(1).stream().map(TabDTO::version).toList());
    verify(bus, times(5)).publish("workbench_tabs_changed", "1");
    verifyNoMoreInteractions(bus);
    doThrow(new IllegalStateException()).when(bus).publish(anyString(), anyString());
    var before = tabs.list(1);
    assertThrows(IllegalStateException.class, () -> tabs.delete(1, c.id(), "2"));
    assertEquals(before, tabs.list(1));
    db.sql("update user_account set disabled_at=current_timestamp where id=1").update();
    assertEquals(
        DomainErrorCode.FORBIDDEN,
        assertThrows(DomainException.class, () -> tabs.delete(1, c.id(), "2")).code());
    assertEquals(before, tabs.list(1));
  }
}
