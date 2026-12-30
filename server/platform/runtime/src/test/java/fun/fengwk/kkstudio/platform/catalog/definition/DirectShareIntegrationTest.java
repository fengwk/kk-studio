package fun.fengwk.kkstudio.platform.catalog.definition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;
import fun.fengwk.kkstudio.platform.events.DirectShareRevoked;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.sharing.DirectShareRepository;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

class DirectShareIntegrationTest {
  private final List<Object> events = new ArrayList<>();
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
    var repository = new DirectShareRepository(jdbc, events::add, mock(NotificationBus.class));
    agents = new AgentShareService(repository);
    environments = new EnvironmentShareService(repository);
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

  private static void denied(Runnable action) {
    assertThatThrownBy(action::run).isInstanceOf(DomainException.class);
  }
}
