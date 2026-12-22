package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.runtime.processor.ShellJobProcessorTest;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

/** Real PostgreSQL execution, cancellation fencing and claim handover scenarios. */
class ShellJobProcessorPostgresTest extends ShellJobProcessorTest {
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
        from environment e join studio_user u on u.id=e.owner_user_id where e.id=?
        """,
        ENV.value());
    return store;
  }
}
