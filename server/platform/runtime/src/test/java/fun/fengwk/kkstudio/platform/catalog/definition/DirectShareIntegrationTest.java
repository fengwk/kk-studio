package fun.fengwk.kkstudio.platform.catalog.definition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.DirectShareRepository.Grant;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareRepository;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;
import fun.fengwk.kkstudio.platform.events.DirectShareRevoked;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

class DirectShareIntegrationTest {
  private final List<Object> events = new ArrayList<>();
  private final NotificationBus notifications = mock(NotificationBus.class);
  private JdbcClient jdbc;
  private TransactionTemplate tx;
  private AgentShareService agents;
  private EnvironmentShareService environments;

  @BeforeEach
  void setup() throws SQLException {
    try (var connection = PostgresSchemaSupport.newConnection()) {
      PostgresSchemaSupport.resetDatabase(connection);
      PostgresSchemaSupport.applyBaseline(connection);
    }
    var pg = PostgresSchemaSupport.POSTGRES;
    var source =
        new SimpleDriverDataSource(
            new Driver(), pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
    jdbc = JdbcClient.create(source);
    tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    var users = new StudioUserLock(jdbc);
    agents =
        new AgentShareService(new AgentShareRepository(jdbc), users, events::add, notifications);
    environments =
        new EnvironmentShareService(
            new EnvironmentShareRepository(jdbc), users, events::add, notifications);
    jdbc.sql(
            "insert into user_account(id,username,password_hash,role) values (1,'alice','x','USER'),(2,'bob','x','USER'),(3,'carol','x','ADMIN')")
        .update();
    jdbc.sql("insert into environment(id,owner_user_id,name,config) values (10,1,'host','{}')")
        .update();
    jdbc.sql(
            "insert into agent(id,owner_user_id,name,driver,runtime,environment_id,cli_permissions) values (11,1,'bot','local','codex',10,'{READ,SHARE}')")
        .update();
  }

  @Test
  void executionRequiresCurrentShellForBuiltinAndCurrentRecipientGrant() {
    jdbc.sql("insert into provider(id,owner_user_id,name,kind) values (20,1,'p','openai')")
        .update();
    jdbc.sql(
            "insert into model(id,owner_user_id,name,kind,provider_id,upstream_model_id,config) values (21,1,'m','MODEL',20,'up','{}')")
        .update();
    jdbc.sql(
            "insert into agent(id,owner_user_id,name,driver,default_model_id,cli_permissions) values (12,1,'builtin','builtin',21,'{READ,SHARE}')")
        .update();
    tx.executeWithoutResult(status -> agents.share(1L, 12L, 2L));
    assertThat(agents.effectiveCliPermissions(1L, 11L, true)).containsExactly("READ", "SHARE");
    assertThat(agents.effectiveCliPermissions(2L, 12L)).containsExactly("READ");
    assertThat(agents.effectiveCliPermissions(2L, 12L, true)).isEmpty();
    jdbc.sql("update agent set tools = '{shell}' where id = 12").update();
    assertThat(agents.effectiveCliPermissions(2L, 12L, true)).containsExactly("READ");
    assertThat(agents.effectiveCliPermissions(3L, 12L, true)).isEmpty();
    jdbc.sql("update agent set cli_permissions = '{SHARE}' where id = 12").update();
    assertThat(agents.effectiveCliPermissions(2L, 12L, true)).isEmpty();
  }

  @Test
  void grantPermissionLeaveAndRevokeInvalidateOnlyParticipants() {
    tx.executeWithoutResult(
        status -> {
          agents.share(1L, 11L, 2L);
          denied(() -> agents.setCliPermissions(2L, 11L, List.of("DELETE")));
          agents.setCliPermissions(2L, 11L, List.of("SHARE"));
          agents.leave(2L, 11L);
          environments.share(1L, 10L, 3L);
          environments.unshare(1L, 10L, 3L);
          verify(notifications, times(3)).publish("space_access", "share:agent:11");
          verify(notifications, times(2)).publish("space_access", "share:environment:10");
          verify(notifications, times(3)).publishAll("assets", List.of("1", "2"));
          verify(notifications, times(2)).publishAll("assets", List.of("1", "3"));
          verifyNoMoreInteractions(notifications);
        });
  }

  @Test
  void onlyRecipientCanChooseWithinLiveCeiling() {
    tx.executeWithoutResult(
        status -> {
          agents.share(1L, 11L, 2L);
          assertThat(agents.effectiveCliPermissions(2L, 11L)).containsExactly("READ");
          assertThat(agents.effectiveCliPermissions(1L, 11L)).containsExactly("READ", "SHARE");
          denied(() -> agents.share(1L, 11L, 1L));
          denied(() -> agents.setCliPermissions(1L, 11L, List.of("READ")));
          jdbc.sql("update agent_share set updated_at = '2000-01-01' where agent_id=11").update();
          denied(() -> agents.setCliPermissions(2L, 11L, List.of("DELETE")));
          denied(() -> agents.setCliPermissions(2L, 11L, List.of("READ", "READ")));
          agents.setCliPermissions(2L, 11L, List.of("SHARE"));
          assertThat(
                  jdbc.sql("select updated_at >= created_at from agent_share where agent_id=11")
                      .query(Boolean.class)
                      .single())
              .isTrue();
          assertThat(agents.effectiveCliPermissions(2L, 11L)).containsExactly("SHARE");
          jdbc.sql("update agent set cli_permissions = '{READ}'").update();
          assertThat(agents.effectiveCliPermissions(2L, 11L)).isEmpty();
          agents.leave(2L, 11L);
          assertThat(agents.currentGrants(2L, Set.of(11L))).isEmpty();
          denied(() -> agents.setCliPermissions(2L, 11L, List.of("READ")));
          agents.share(1L, 11L, 2L);
          assertThat(agents.effectiveCliPermissions(2L, 11L)).containsExactly("READ");
          assertThat(events).containsExactly(new DirectShareRevoked(AssetType.AGENT, 11L, 1L, 2L));
        });
  }

  @Test
  void directOnlyAndDisabledRecipientCanStillBeRevoked() {
    tx.executeWithoutResult(
        status -> {
          denied(() -> environments.share(1L, 10L, 1L));
          denied(() -> environments.share(3L, 10L, 2L));
          environments.share(1L, 10L, 2L);
          denied(() -> environments.share(2L, 10L, 3L));
          denied(() -> environments.list(2L, 10L));
          denied(() -> environments.unshare(3L, 10L, 2L));
          assertThat(environments.list(1L, 10L)).hasSize(1);
          assertThat(environments.currentGrants(2L, Set.of(10L, 11L))).containsExactly(10L);
          jdbc.sql("update user_account set disabled_at=now() where id=2").update();
          assertThat(environments.currentGrants(2L, Set.of(10L))).isEmpty();
          denied(() -> agents.share(1L, 11L, 2L));
          denied(() -> environments.leave(2L, 10L));
          environments.unshare(1L, 10L, 2L);
          assertThat(environments.list(1L, 10L)).isEmpty();
          denied(() -> environments.unshare(1L, 10L, 2L));
          assertThat(events)
              .containsExactly(new DirectShareRevoked(AssetType.ENVIRONMENT, 10L, 1L, 2L));
        });
  }

  @Test
  void currentGrantRequiresLiveAssetAndOwnerButOwnerDisableDoesNotPreventLeave() {
    tx.executeWithoutResult(
        status -> {
          jdbc.sql("update agent set cli_permissions = '{SHARE}'").update();
          agents.share(1L, 11L, 2L);
          denied(() -> agents.share(1L, 11L, 2L));
          assertThat(agents.effectiveCliPermissions(2L, 11L)).isEmpty();
          agents.setCliPermissions(2L, 11L, List.of("SHARE"));
          environments.share(1L, 10L, 2L);
          jdbc.sql("update environment set deleted_at=now() where id=10").update();
          assertThat(environments.currentGrants(2L, Set.of(10L))).isEmpty();
          assertThat(agents.currentGrants(2L, Set.of(11L))).containsExactly(11L);
          jdbc.sql("update user_account set disabled_at=now() where id=1").update();
          assertThat(agents.currentGrants(2L, Set.of(11L))).isEmpty();
          assertThat(agents.effectiveCliPermissions(2L, 11L)).isEmpty();
          denied(() -> agents.setCliPermissions(2L, 11L, List.of("SHARE")));
          agents.leave(2L, 11L);
        });
  }

  @Test
  void borrowedIdsAndGrantLocksFollowCurrentRecipient() {
    tx.executeWithoutResult(
        status -> {
          agents.share(1L, 11L, 2L);
          environments.share(1L, 10L, 2L);
          assertThat(agents.borrowedIds(2L)).containsExactly(11L);
          assertThat(environments.borrowedIds(2L)).containsExactly(10L);
          assertThat(agents.borrowedIds(1L)).isEmpty();
          var pairs = Set.of(new Grant(2L, 11L), new Grant(3L, 11L), new Grant(3L, 10L));
          assertThat(agents.currentGrants(pairs)).containsExactly(new Grant(2L, 11L));
          assertThat(environments.currentGrants(pairs)).isEmpty();
          assertThat(environments.currentGrants(Set.of(new Grant(2L, 10L))))
              .containsExactly(new Grant(2L, 10L));
          assertThat(agents.lockGrant(3L, 11L)).isFalse();
          assertThat(environments.lockGrant(1L, 10L)).isFalse();
          assertThat(agents.lockGrant(2L, 11L)).isTrue();
          assertThat(environments.lockGrant(2L, 10L)).isTrue();
          agents.unshare(1L, 11L, 2L);
          environments.leave(2L, 10L);
          assertThat(agents.lockGrant(2L, 11L)).isFalse();
          assertThat(environments.borrowedIds(2L)).isEmpty();
        });
  }

  @Test
  void grantCheckOnlyLocksGrantRowsUntilCommit() throws SQLException {
    tx.executeWithoutResult(
        status -> {
          agents.share(1L, 11L, 2L);
          environments.share(1L, 10L, 2L);
        });
    try (var other = PostgresSchemaSupport.newConnection()) {
      var probe = JdbcClient.create(new SingleConnectionDataSource(other, true));
      String grants =
          "select s.agent_id from agent_share s cross join environment_share e for update skip locked";
      tx.executeWithoutResult(
          status -> {
            assertThat(agents.lockGrant(2L, 11L)).isTrue();
            assertThat(environments.lockGrant(2L, 10L)).isTrue();
            assertThat(
                    probe
                        .sql("select agent_id from agent_share for update skip locked")
                        .query(Long.class)
                        .list())
                .isEmpty();
            assertThat(
                    probe
                        .sql("select environment_id from environment_share for update skip locked")
                        .query(Long.class)
                        .list())
                .isEmpty();
            assertThat(
                    probe
                        .sql(
                            "select a.id from agent a cross join environment e for update skip locked")
                        .query(Long.class)
                        .list())
                .containsExactly(11L);
          });
      assertThat(probe.sql(grants).query(Long.class).list()).containsExactly(11L);
    }
  }

  private static void denied(Runnable action) {
    assertThatThrownBy(action::run).isInstanceOf(DomainException.class);
  }
}
