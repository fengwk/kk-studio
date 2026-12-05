package fun.fengwk.kkstudio.platform.environment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonMcpServerConfiguration;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentBindCodeDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.McpSecretUpdateDTO;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Owner-scoped environment management and one-time binding against the real PostgreSQL schema. */
class EnvironmentOwnerManagementIntegrationTest extends EnvironmentNotificationTestSupport {

  @Autowired private EnvironmentService service;
  @Autowired private EnvironmentRepository repository;
  @Autowired private JdbcClient jdbc;

  /** Same names may belong to different users, but NFKC-equivalent names collide for one owner. */
  @Test
  void environmentNamesAreNormalizedAndScopedToOwner() {
    UUID ownerA = createOwner("owner-a");
    UUID ownerB = createOwner("owner-b");

    EnvironmentDTO first = service.create(ownerA, create("Ａlpha"));
    EnvironmentDTO sameNameOtherOwner = service.create(ownerB, create("Alpha"));

    assertThat(first.getId()).isNotEqualTo(sameNameOtherOwner.getId());
    assertThrows(DomainException.class, () -> service.create(ownerA, create("Alpha")));
  }

  /** A different owner cannot read, update, archive, or delete another owner's environment. */
  @Test
  void crudIsDeniedAcrossOwners() {
    UUID owner = createOwner("crud-owner");
    UUID stranger = createOwner("crud-stranger");
    jdbc.sql("update studio_user set role = 'ADMIN' where id = :id").param("id", stranger).update();
    EnvironmentDTO created = service.create(owner, create("private-env"));
    EnvironmentId id = EnvironmentId.parse(created.getId());

    assertThrows(DomainException.class, () -> service.get(stranger, id));
    assertThrows(
        DomainException.class, () -> service.update(stranger, id, update(created.getVersion())));
    assertThrows(DomainException.class, () -> service.archive(stranger, id, created.getVersion()));
    assertThrows(DomainException.class, () -> service.delete(stranger, id, created.getVersion()));
    assertThat(service.get(owner, id).getName()).isEqualTo("private-env");
  }

  /**
   * Reissue supersedes a bind code; expiry, single use, token rotation and disabled owners are
   * enforced.
   */
  @Test
  void bindingCodeExpiresReissuesAndRedeemsOnceForEnabledOwner() {
    UUID owner = createOwner("bind-owner");
    EnvironmentDTO created = service.create(owner, create("bind-env"));
    EnvironmentId id = EnvironmentId.parse(created.getId());
    EnvironmentBindCodeDTO expired = service.issueBindCode(owner, id, created.getVersion());
    assertThat(
            jdbc.sql(
                    "select cast(:expiresAt as timestamptz) > statement_timestamp() + interval '4 minutes'")
                .param("expiresAt", Timestamp.from(expired.getExpiresAt()))
                .query(Boolean.class)
                .single())
        .isTrue();
    jdbc.sql(
            "update environment set bind_code_expires_at = current_timestamp - interval '1 second' where id = :id")
        .param("id", id.value())
        .update();
    assertThat(service.redeemBindCode(created.getId(), expired.getCode())).isEmpty();

    String oldToken = "old-daemon-token";
    jdbc.sql("update environment set registration_token_hash = :hash where id = :id")
        .param("hash", RegistrationTokens.hash(oldToken))
        .param("id", id.value())
        .update();
    assertThat(repository.getByRegistrationTokenHash(RegistrationTokens.hash(oldToken)).getId())
        .isEqualTo(id.value());
    EnvironmentBindCodeDTO prior = service.issueBindCode(owner, id, created.getVersion());
    EnvironmentBindCodeDTO current = service.issueBindCode(owner, id, created.getVersion());
    assertThat(current.getCode()).isNotEqualTo(prior.getCode());
    assertThat(service.redeemBindCode(created.getId(), prior.getCode())).isEmpty();
    var redeemed = service.redeemBindCode(created.getId(), current.getCode()).orElseThrow();

    assertThat(redeemed.getDaemonToken()).isNotEqualTo(oldToken);
    assertThat(service.redeemBindCode(created.getId(), current.getCode())).isEmpty();
    assertThat(repository.getByRegistrationTokenHash(RegistrationTokens.hash(oldToken))).isNull();
    assertThat(
            repository
                .getByRegistrationTokenHash(RegistrationTokens.hash(redeemed.getDaemonToken()))
                .getId())
        .isEqualTo(id.value());

    EnvironmentDTO disabledEnvironment = service.create(owner, create("disabled-env"));
    EnvironmentId disabledId = EnvironmentId.parse(disabledEnvironment.getId());
    EnvironmentBindCodeDTO disabledCode =
        service.issueBindCode(owner, disabledId, disabledEnvironment.getVersion());
    jdbc.sql("update studio_user set disabled_at = current_timestamp where id = :id")
        .param("id", owner)
        .update();
    assertThat(service.redeemBindCode(disabledEnvironment.getId(), disabledCode.getCode()))
        .isEmpty();
  }

  /**
   * Archive clears platform credentials; product share revocation is owned by the optional port.
   */
  @Test
  void archiveClearsCredentialsAndReferencedEnvironmentCannotBeDeleted() throws Exception {
    UUID owner = createOwner("archive-owner");
    try (EnvironmentChannelListener listener = listen();
        ArchivedTopicListener archivedTopic = new ArchivedTopicListener()) {
      EnvironmentDTO created = service.create(owner, create("archive-env"));
      listener.assertNotification(created.getId());
      EnvironmentId id = EnvironmentId.parse(created.getId());
      String oldToken = "archived-daemon-token";
      jdbc.sql("update environment set registration_token_hash = :hash where id = :id")
          .param("hash", RegistrationTokens.hash(oldToken))
          .param("id", id.value())
          .update();
      assertThat(
              jdbc.sql("select registration_token_hash from environment where id = :id")
                  .param("id", id.value())
                  .query(String.class)
                  .single())
          .isEqualTo(RegistrationTokens.hash(oldToken));
      EnvironmentBindCodeDTO code = service.issueBindCode(owner, id, created.getVersion());
      UUID spaceId = UUID.randomUUID();
      jdbc.sql("insert into chat_space(id, title) values (:id, 'space')")
          .param("id", spaceId)
          .update();
      jdbc.sql(
              "insert into chat_space_member(chat_space_id, user_id, role) values (:space, :owner, 'OWNER')")
          .param("space", spaceId)
          .param("owner", owner)
          .update();
      jdbc.sql(
              "insert into chat_space_environment(chat_space_id, environment_id, shared_by_user_id) values (:space, :environment, :owner)")
          .param("space", spaceId)
          .param("environment", id.value())
          .param("owner", owner)
          .update();
      jdbc.sql(
              "insert into durable_work(target_type, target_id, available_at, wake_version, required_environment_id) values ('TEST', :target, current_timestamp, 1, :environment)")
          .param("target", UUID.randomUUID())
          .param("environment", id.value())
          .update();

      TransactionTemplate transaction = new TransactionTemplate(transactionManager);
      transaction.executeWithoutResult(
          status -> {
            service.archive(owner, id, created.getVersion());
            status.setRollbackOnly();
          });
      listener.assertSilent();
      archivedTopic.assertSilent();
      assertThat(
              jdbc.sql("select archived_at is null from environment where id = :id")
                  .param("id", id.value())
                  .query(Boolean.class)
                  .single())
          .isTrue();
      assertThat(
              jdbc.sql("select registration_token_hash from environment where id = :id")
                  .param("id", id.value())
                  .query(String.class)
                  .single())
          .isEqualTo(RegistrationTokens.hash(oldToken));
      assertThat(
              jdbc.sql("select bind_code_hash from environment where id = :id")
                  .param("id", id.value())
                  .query(String.class)
                  .single())
          .isEqualTo(RegistrationTokens.hash(code.getCode()));
      assertThat(
              jdbc.sql("select count(*) from chat_space_environment where environment_id = :id")
                  .param("id", id.value())
                  .query(Long.class)
                  .single())
          .isEqualTo(1L);

      EnvironmentDTO archived = service.archive(owner, id, created.getVersion());
      listener.assertNotification(created.getId());
      archivedTopic.assertPayload(created.getId());
      assertThat(archived.getArchivedAt()).isNotNull();
      assertThat(
              jdbc.sql("select registration_token_hash from environment where id = :id")
                  .param("id", id.value())
                  .query(String.class)
                  .optional())
          .isEmpty();
      assertThat(
              jdbc.sql("select bind_code_hash from environment where id = :id")
                  .param("id", id.value())
                  .query(String.class)
                  .optional())
          .isEmpty();
      assertThat(
              jdbc.sql("select bind_code_expires_at is null from environment where id = :id")
                  .param("id", id.value())
                  .query(Boolean.class)
                  .single())
          .isTrue();
      assertThat(
              jdbc.sql("select count(*) from chat_space_environment where environment_id = :id")
                  .param("id", id.value())
                  .query(Long.class)
                  .single())
          .isEqualTo(1L);
      assertThat(service.redeemBindCode(created.getId(), code.getCode())).isEmpty();
      assertThrows(DomainException.class, () -> service.delete(owner, id, archived.getVersion()));
    }
  }

  /**
   * MCP secrets persist for daemon configuration but are absent from cards and configuration
   * export.
   */
  @Test
  void mcpSecretsPersistButAreNeverReturnedOrExported() {
    UUID owner = createOwner("secret-owner");
    EnvironmentCreateDTO request = create("secret-env");
    DaemonMcpServerConfiguration server = new DaemonMcpServerConfiguration();
    server.setType("stdio");
    server.setCommand("mcp-server");
    request.getDaemonConfig().setMcpServers(Map.of("server", server));
    McpSecretUpdateDTO secret = new McpSecretUpdateDTO();
    secret.setEnv(Map.of("API_KEY", SecretUpdate.set("secret-value")));
    request.setMcpSecretPatch(Map.of("server", secret));

    EnvironmentDTO card = service.create(owner, request);
    EnvironmentDTO read = service.get(owner, EnvironmentId.parse(card.getId()));
    String persisted =
        jdbc.sql("select daemon_config::text from environment where id = :id")
            .param("id", UUID.fromString(card.getId()))
            .query(String.class)
            .single();
    assertThat(persisted).contains("secret-value");
    assertThat(card.getDaemonConfig().getMcpServers().get("server").getEnv()).isNull();
    assertThat(read.getDaemonConfig().getMcpServers().get("server").getEnv()).isNull();
    assertThat(repository.listAll())
        .singleElement()
        .satisfies(
            environment ->
                assertThat(environment.getDaemonConfig().getMcpServers().get("server").getEnv())
                    .isNull());
    assertThat(repository.listAll().toString()).doesNotContain("secret-value");
  }

  private UUID createOwner(String username) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "insert into studio_user(id, username, password_hash, role) values (:id, :username, 'test', 'USER')")
        .param("id", id)
        .param("username", username)
        .update();
    return id;
  }

  private static EnvironmentCreateDTO create(String name) {
    EnvironmentCreateDTO request = new EnvironmentCreateDTO();
    request.setName(name);
    DaemonConfigDTO config = new DaemonConfigDTO();
    config.setStudioUrl("https://studio.example.com");
    request.setDaemonConfig(config);
    return request;
  }

  private static EnvironmentUpdateDTO update(long version) {
    EnvironmentUpdateDTO request = new EnvironmentUpdateDTO();
    request.setExpectedVersion(version);
    request.setDaemonConfig(new DaemonConfigDTO());
    request.getDaemonConfig().setStudioUrl("https://studio.example.com");
    return request;
  }

  /** Independent PostgreSQL observer for the archive-specific commit-only topic. */
  private static final class ArchivedTopicListener implements AutoCloseable {
    private final Connection connection;
    private final PGConnection notifications;

    ArchivedTopicListener() throws SQLException {
      connection = PostgresSchemaSupport.newConnection();
      connection.setAutoCommit(true);
      notifications = connection.unwrap(PGConnection.class);
      try (Statement statement = connection.createStatement()) {
        statement.execute("listen " + EnvironmentChangeNotifier.ARCHIVED_TOPIC);
      }
    }

    void assertPayload(String expected) {
      assertThat(messages(5_000)).containsExactly(expected);
    }

    void assertSilent() {
      assertThat(messages(250)).isEmpty();
    }

    private List<String> messages(int timeoutMillis) {
      try {
        PGNotification[] received = notifications.getNotifications(timeoutMillis);
        List<String> payloads = new ArrayList<>();
        if (received != null) {
          for (PGNotification notification : received) {
            assertThat(notification.getName()).isEqualTo(EnvironmentChangeNotifier.ARCHIVED_TOPIC);
            payloads.add(notification.getParameter());
          }
        }
        return payloads;
      } catch (SQLException error) {
        throw new IllegalStateException("archive topic observation failed", error);
      }
    }

    @Override
    public void close() throws SQLException {
      connection.close();
    }
  }
}
