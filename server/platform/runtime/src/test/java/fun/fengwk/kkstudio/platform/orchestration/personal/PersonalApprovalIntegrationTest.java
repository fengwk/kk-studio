package fun.fengwk.kkstudio.platform.orchestration.personal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.CliConfirmations;
import fun.fengwk.kkstudio.platform.account.CliConfirmations.Action;
import fun.fengwk.kkstudio.platform.account.CliConfirmations.Pending;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareRepository;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

class PersonalApprovalIntegrationTest {
  private CliConfirmations approvals;
  private final ModelService models = mock();
  private final String token = new UUID(1, 2).toString();
  private JdbcClient jdbc;
  private PersonalApprovalService service;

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
    approvals = spy(new CliConfirmations(jdbc));
    var users = new StudioUserLock(jdbc);
    var shares =
        new EnvironmentShareService(
            new EnvironmentShareRepository(jdbc), users, event -> {}, mock());
    service =
        new PersonalApprovalService(
            new DataSourceTransactionManager(source),
            jdbc,
            users,
            approvals,
            mock(),
            mock(),
            shares,
            mock(),
            models,
            mock(),
            mock());
    jdbc.sql(
            "insert into user_account(id,username,password_hash,role) values (1,'alice','x','USER'),(2,'bob','x','USER')")
        .update();
    jdbc.sql(
            "insert into environment(id,owner_user_id,name,config,version) values (10,1,'Host','{}',3)")
        .update();
    jdbc.sql("insert into provider(id,owner_user_id,name,kind) values (20,1,'p','openai')")
        .update();
    jdbc.sql(
            "insert into model(id,owner_user_id,name,kind,provider_id,upstream_model_id,config) values (21,1,'Model','MODEL',20,'up','{}')")
        .update();
  }

  private ExecutionResult call(String op, BooleanSupplier authorized, String... args) {
    var execution = new Execution(11L, 1L, 3L, 4L, 5L, 6L, 7L, "/tmp", 8L);
    return new PersonalCommand(op, JsonMapper.builder().build(), service::execute)
        .execute(new ExecutionRequest(execution, 9L, List.of(args), null, null, authorized));
  }

  @Test
  void shareBindsCurrentVersionRecipientAndExecutionAndRechecksEligibility() {
    String op = "user.environment.share";
    var action = new Action(1L, 9L, op, 10L, "Host", 3L, 2L, null);
    var preview = call(op, () -> true, "10", "--user", "2").getResultJson();
    var pending = JsonMapper.builder().build().readValue(preview, Pending.class);
    verify(approvals).request(action);
    String token = approvals.approve(1L, UUID.fromString(pending.requestId()), "Host");
    assertThat(preview)
        .contains("/confirm-cli/" + pending.requestId(), "confirmationRequired")
        .doesNotContain(token);
    assertThat(jdbc.sql("select count(*) from environment_share").query(Integer.class).single())
        .isZero();
    jdbc.sql("update user_account set disabled_at=now() where id=2").update();
    assertThat(call(op, () -> true, "10", "--user", "2", "--confirmation", token).getErrorCode())
        .isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    verify(approvals, never()).consume(any(), any());
    jdbc.sql("update user_account set disabled_at=null where id=2").update();
    assertThat(call(op, () -> true, "10", "--user", "2", "--confirmation", token).getResultJson())
        .contains("shared");
    verify(approvals).consume(action, token);
    assertThat(
            jdbc.sql("select user_id from environment_share where environment_id=10")
                .query(Long.class)
                .single())
        .isEqualTo(2L);
  }

  @Test
  void modelDeletionRejectsWrongKindStaleVersionAndRevocationAndRollsBackConsumptionOnFailure() {
    String op = "user.model.delete";
    assertThat(
            call("user.model-group.delete", () -> true, "21", "--expect-version", "0")
                .getErrorCode())
        .isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    assertThat(call(op, () -> true, "21", "--expect-version", "2").getResultJson())
        .contains("VERSION_CONFLICT");
    var auth = mock(BooleanSupplier.class);
    when(auth.getAsBoolean()).thenReturn(true, false);
    assertThat(
            call(op, auth, "21", "--expect-version", "0", "--confirmation", token).getErrorCode())
        .isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    verifyNoInteractions(approvals, models);
    var action = new Action(1L, 9L, op, 21L, "Model", 0L, null, null);
    var pending =
        JsonMapper.builder()
            .build()
            .readValue(
                call(op, () -> true, "21", "--expect-version", "0").getResultJson(), Pending.class);
    String token = approvals.approve(1L, UUID.fromString(pending.requestId()), "Model");
    doThrow(DomainException.inUse("model", "busy")).when(models).deleteModel(1L, "Model", 0L);
    assertThat(
            call(op, () -> true, "21", "--expect-version", "0", "--confirmation", token)
                .getResultJson())
        .contains("IN_USE");
    verify(approvals).consume(action, token);
    assertThat(
            jdbc.sql("select count(*) from user_cli_confirmation where token_hash is not null")
                .query(Long.class)
                .single())
        .isOne();
  }
}
