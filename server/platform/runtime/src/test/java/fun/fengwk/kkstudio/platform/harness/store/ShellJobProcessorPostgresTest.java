package fun.fengwk.kkstudio.platform.harness.store;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.runtime.processor.ShellJobProcessorTest;
import fun.fengwk.kkstudio.harness.runtime.processor.ShellJobSweep;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Real PostgreSQL execution, cancellation fencing and claim handover scenarios. */
class ShellJobProcessorPostgresTest extends ShellJobProcessorTest {
  @Test
  void offlineExpiryIsConcurrentAndSkipsLiveLease() throws Exception {
    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    Long initial = jdbc.queryForObject("select id from harness_shell_job", Long.class);
    Long expired =
        store.transaction(
            tx -> {
              var template = tx.shellJobs().find(initial).orElseThrow();
              tx.threads().lock(template.threadId()).orElseThrow();
              var now = tx.now();
              Long id = tx.nextId();
              StoreTestSupport.registerShellJob(
                  tx,
                  new ShellJob(
                      id,
                      template.threadId(),
                      template.turnStartEntryId(),
                      ENV,
                      "expired",
                      "Expired",
                      template.request(),
                      ShellJobStatus.READY,
                      null,
                      null,
                      null,
                      now.minusSeconds(600),
                      now.minusSeconds(600),
                      null,
                      null,
                      now.minusSeconds(300)));
              return id;
            });
    Long ownerThread =
        store.transaction(tx -> tx.shellJobs().find(expired).orElseThrow().threadId());
    jdbc.update(
        "update durable_work set lease_token = gen_random_uuid(), lease_until = now() + interval '1 minute' where target_kind = 'JOB' and target_id = ?",
        expired);
    new ShellJobSweep(store).sweep();
    assertEquals(
        ShellJobStatus.READY,
        store.transaction(tx -> tx.shellJobs().find(expired).orElseThrow().status()));
    jdbc.update(
        "update durable_work set lease_token = null, lease_until = null where target_kind = 'JOB' and target_id = ?",
        expired);
    var start = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var first =
          workers.submit(
              () -> {
                start.await();
                new ShellJobSweep(store).sweep();
                return null;
              });
      var second =
          workers.submit(
              () -> {
                start.await();
                new ShellJobSweep(store).sweep();
                return null;
              });
      start.countDown();
      first.get(10, TimeUnit.SECONDS);
      second.get(10, TimeUnit.SECONDS);
    }
    assertTrue(store.<Boolean>transaction(tx -> tx.shellJobs().find(expired).isEmpty()));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from harness_thread_command where thread_id = ? and key_kind = 'JOB_RESULT' and idempotency_key = ? and kind = 'NOTIFICATION'",
            Integer.class,
            ownerThread,
            CommandKeyKind.JOB_RESULT.forInvocation(expired)));
    assertEquals(
        JobStatus.TIMED_OUT,
        store.transaction(
            tx ->
                ((NotificationCommandPayload)
                        tx.commands()
                            .findByIdempotencyKey(
                                ownerThread,
                                CommandKeyKind.JOB_RESULT,
                                CommandKeyKind.JOB_RESULT.forInvocation(expired))
                            .orElseThrow()
                            .payload())
                    .notification()
                    .job()
                    .status()));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from durable_work where target_kind = 'JOB' and target_id = ?",
            Integer.class,
            expired));
  }

  @Override
  protected UUID replacementNode() {
    UUID node = UUID.randomUUID();
    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    jdbc.update(
        "insert into cluster_node(id,internal_url,lease_until) values (?, 'http://localhost:2', now() + interval '1 hour')",
        node);
    jdbc.update(
        "update environment_connection set cluster_node_id = ? where environment_id = ?",
        node,
        ENV.value());
    return node;
  }

  @Override
  protected HarnessStore createStore() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    PostgresqlHarnessStoreFixture.seedEnvironment(ENV.value());
    JdbcTemplate jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    jdbc.update(
        """
        insert into cluster_node(id,internal_url,lease_until)
        values ('00000000-0000-0000-0000-000000000386', 'http://localhost:1', now()+interval '1 hour')
        """);
    jdbc.update(
        """
        insert into environment_connection(environment_id,cluster_node_id,lease_token,daemon_instance_id,
          route_generation,daemon_public_key,status,ready_metadata,last_seen_at,lease_until,owner_authorization_epoch)
        select e.id,'00000000-0000-0000-0000-000000000386',gen_random_uuid(),gen_random_uuid(),
          gen_random_uuid(),decode(repeat('01',32),'hex'),'READY','{}'::jsonb,now(),now()+interval '1 hour',u.authorization_epoch
        from environment e join user_account u on u.id=e.owner_user_id where e.id=?
        """,
        ENV.value());
    return store;
  }
}
