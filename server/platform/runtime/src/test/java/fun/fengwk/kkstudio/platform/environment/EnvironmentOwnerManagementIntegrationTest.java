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
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentBindCodeDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.McpSecretUpdateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerUpdateDTO;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentChangeNotifier;
import fun.fengwk.kkstudio.platform.environment.registry.RegistrationTokens;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Owner-scoped environment management and one-time binding against the real PostgreSQL schema. */
class EnvironmentOwnerManagementIntegrationTest extends EnvironmentNotificationTestSupport {

  @Autowired private EnvironmentService service;
  @Autowired private McpServerService servers;
  @Autowired private StudioNoiseKeys keys;
  @Autowired private EnvironmentRepository repository;
  @Autowired private JdbcClient jdbc;

  /** Same names may belong to different users, but NFKC-equivalent names collide for one owner. */
  @Test
  void environmentNamesAreNormalizedAndScopedToOwner() {
    Long ownerA = createOwner("owner-a");
    Long ownerB = createOwner("owner-b");

    EnvironmentDTO first = service.create(ownerA, create("Ａlpha"));
    EnvironmentDTO sameNameOtherOwner = service.create(ownerB, create("Alpha"));

    assertThat(first.getId()).isNotEqualTo(sameNameOtherOwner.getId());
    assertThrows(DomainException.class, () -> service.create(ownerA, create("Alpha")));
  }

  /** A different owner cannot read, update, archive, or delete another owner's environment. */
  @Test
  void crudIsDeniedAcrossOwners() {
    Long owner = createOwner("crud-owner");
    Long stranger = createOwner("crud-stranger");
    jdbc.sql("update user_account set role = 'ADMIN' where id = :id")
        .param("id", stranger)
        .update();
    EnvironmentDTO created = service.create(owner, create("private-env"));
    EnvironmentId id = EnvironmentId.parse(created.getId());

    assertThrows(DomainException.class, () -> service.get(stranger, id));
    assertThrows(
        DomainException.class, () -> service.update(stranger, id, update(created.getVersion())));
    assertThrows(DomainException.class, () -> service.delete(stranger, id, created.getVersion()));
    assertThat(service.get(owner, id).getName()).isEqualTo("private-env");
  }

  /**
   * Reissue supersedes a bind code; expiry, single use, token rotation and disabled owners are
   * enforced.
   */
  @Test
  void bindingCodeExpiresReissuesAndRedeemsOnceForEnabledOwner() {
    Long owner = createOwner("bind-owner");
    EnvironmentDTO created = service.create(owner, create("bind-env"));
    EnvironmentId id = EnvironmentId.parse(created.getId());
    EnvironmentBindCodeDTO expired = service.issueBindCode(owner, id, created.getVersion());
    assertThat(
            jdbc.sql(
                    "select cast(:expiresAt as timestamptz) > statement_timestamp() + interval '29 minutes'")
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
    assertThat(repository.getById(id.value()).getRegistrationTokenHash())
        .isEqualTo(RegistrationTokens.hash(oldToken));
    EnvironmentBindCodeDTO prior = service.issueBindCode(owner, id, created.getVersion());
    EnvironmentBindCodeDTO current = service.issueBindCode(owner, id, created.getVersion());
    assertThat(current.getCode()).isNotEqualTo(prior.getCode());
    assertThat(service.redeemBindCode(created.getId(), prior.getCode())).isEmpty();
    assertThat(service.redeemBindCode("0" + created.getId(), current.getCode())).isEmpty();
    var redeemed = service.redeemBindCode(created.getId(), current.getCode()).orElseThrow();

    assertThat(redeemed.getDeploymentId()).isEqualTo(keys.deploymentId().toString());
    assertThat(redeemed.getDaemonToken()).isNotEqualTo(oldToken);
    assertThat(service.redeemBindCode(created.getId(), current.getCode())).isEmpty();
    assertThat(repository.getById(id.value()).getRegistrationTokenHash())
        .isEqualTo(RegistrationTokens.hash(redeemed.getDaemonToken()));

    EnvironmentDTO disabledEnvironment = service.create(owner, create("disabled-env"));
    EnvironmentId disabledId = EnvironmentId.parse(disabledEnvironment.getId());
    EnvironmentBindCodeDTO disabledCode =
        service.issueBindCode(owner, disabledId, disabledEnvironment.getVersion());
    jdbc.sql("update user_account set disabled_at = current_timestamp where id = :id")
        .param("id", owner)
        .update();
    assertThat(service.redeemBindCode(disabledEnvironment.getId(), disabledCode.getCode()))
        .isEmpty();
  }

  /**
   * Deleting a referenced Environment soft-deletes the row, clears credentials, hides it from owner
   * views, and releases the active name uniqueness index so the owner can reuse the name.
   */
  @Test
  void deleteSoftDeletesReferencedEnvironmentClearsCredentialsAndReleasesName() throws Exception {
    Long owner = createOwner("archive-owner");
    try (EnvironmentChannelListener listener = listen();
        DeletedTopicListener deletedTopic = new DeletedTopicListener()) {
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
      Long spaceId = TestIds.next();
      jdbc.sql("insert into space(id, title) values (:id, 'space')").param("id", spaceId).update();
      jdbc.sql("insert into space_member(space_id, user_id, role) values (:space, :owner, 'OWNER')")
          .param("space", spaceId)
          .param("owner", owner)
          .update();
      jdbc.sql(
              "insert into space_environment(space_id, environment_id, shared_by_user_id) values (:space, :environment, :owner)")
          .param("space", spaceId)
          .param("environment", id.value())
          .param("owner", owner)
          .update();
      jdbc.sql(
              "insert into durable_work(target_kind, target_id, available_at, wake_version, route_key) values ('TEST', :target, current_timestamp, 1, :environment)")
          .param("target", TestIds.next())
          .param("environment", id.value())
          .update();

      TransactionTemplate transaction = new TransactionTemplate(transactionManager);
      transaction.executeWithoutResult(
          status -> {
            service.delete(owner, id, created.getVersion());
            status.setRollbackOnly();
          });
      listener.assertSilent();
      deletedTopic.assertSilent();
      assertThat(
              jdbc.sql("select deleted_at is null from environment where id = :id")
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
              jdbc.sql("select count(*) from space_environment where environment_id = :id")
                  .param("id", id.value())
                  .query(Long.class)
                  .single())
          .isEqualTo(1L);

      service.delete(owner, id, created.getVersion());
      listener.assertNotification(created.getId());
      deletedTopic.assertPayload(created.getId());
      assertThat(
              jdbc.sql("select deleted_at is not null from environment where id = :id")
                  .param("id", id.value())
                  .query(Boolean.class)
                  .single())
          .isTrue();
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
      assertThat(service.list(owner)).isEmpty();
      assertThrows(DomainException.class, () -> service.get(owner, id));
      assertThat(service.redeemBindCode(created.getId(), code.getCode())).isEmpty();

      EnvironmentDTO recreated = service.create(owner, create("archive-env"));
      assertThat(recreated.getId()).isNotEqualTo(created.getId());
      listener.assertNotification(recreated.getId());
    }
  }

  /** MCP secrets persist for daemon configuration but are absent from cards and reads. */
  @Test
  void mcpSecretsPersistButAreNeverReturned() throws SQLException {
    Long owner = createOwner("secret-owner");
    EnvironmentCreateDTO request = create("secret-env");
    McpServerConfigDTO server = new McpServerConfigDTO();
    server.setType("stdio");
    server.setCommand("mcp-server");

    McpSecretUpdateDTO secret = new McpSecretUpdateDTO();
    secret.setEnv(Map.of("API_KEY", new SecretUpdate(SecretUpdate.Operation.SET, "secret-value")));
    var asset = servers.create(owner, new McpServerCreateDTO("server", server, secret));
    long id = Long.parseLong(asset.id());
    assertThat(asset.secretConfigured()).containsEntry("env.API_KEY", true);
    request.setMcpServerIds(List.of(asset.id(), asset.id()));
    assertThrows(DomainException.class, () -> service.create(owner, request));
    request.setMcpServerIds(List.of(asset.id()));
    request.setVariables(Map.of("REGION", new SecretUpdate(SecretUpdate.Operation.SET, "example")));
    Long other = createOwner("other-secret");
    assertThrows(DomainException.class, () -> service.create(other, request));
    assertThrows(DomainException.class, () -> servers.get(other, id));
    EnvironmentDTO card = service.create(owner, request);
    assertThat(card.getMcpServerIds()).containsExactly(asset.id());
    assertThrows(DomainException.class, () -> servers.delete(owner, id, asset.version()));
    try (var listener = listen()) {
      servers.update(owner, id, new McpServerUpdateDTO(asset.version(), "renamed", server, null));
      listener.assertNotification(card.getId());
    }
    var updated = servers.get(owner, id);
    assertThrows(
        DomainException.class,
        () ->
            servers.update(
                owner, id, new McpServerUpdateDTO(asset.version(), "stale", server, null)));
    var envId = EnvironmentId.parse(card.getId());
    var read = service.get(owner, envId);
    assertThat(read.getVersion()).isEqualTo(card.getVersion() + 1);
    assertThat(
            repository
                .runtimeConfig(repository.getById(envId.value()))
                .getMcpServers()
                .get("renamed")
                .getEnv())
        .containsEntry("API_KEY", "secret-value");
    assertThat(read.getVariables()).containsEntry("REGION", true);
    var detach = update(read.getVersion());
    detach.setVariables(Map.of("REGION", SecretUpdate.clear()));
    assertThat(service.update(owner, envId, detach).getVariables()).isEmpty();
    servers.delete(owner, id, updated.version());
    assertThat(servers.list(owner)).isEmpty();
  }

  @Test
  void assetHintsFollowCommittedUpdateAndSoftDeleteOnly() throws SQLException {
    Long owner = createOwner("asset-owner");
    Long recipient = createOwner("asset-recipient");
    var created = service.create(owner, create("shared"));
    var id = EnvironmentId.parse(created.getId());
    jdbc.sql("insert into environment_share(environment_id,user_id) values (?,?)")
        .params(id.value(), recipient)
        .update();
    jdbc.sql(
            "insert into durable_work(target_kind,target_id,available_at,wake_version,route_key) values ('TEST',?,current_timestamp,1,?)")
        .params(TestIds.next(), id.value())
        .update();
    var grants = new EnvironmentShareRepository(jdbc);
    try (var connection = PostgresSchemaSupport.newConnection();
        var statement = connection.createStatement()) {
      statement.execute("listen assets");
      var pg = connection.unwrap(PGConnection.class);
      var updated = service.update(owner, id, update(created.getVersion()));
      assertThat(pg.getNotifications(5000))
          .extracting(PGNotification::getParameter)
          .containsExactlyInAnyOrder(owner.toString(), recipient.toString());
      assertThrows(DomainException.class, () -> service.delete(owner, id, created.getVersion()));
      new TransactionTemplate(transactionManager)
          .executeWithoutResult(
              status -> {
                service.delete(owner, id, updated.getVersion());
                assertThat(grants.recipientIds(id.value())).isEmpty();
                status.setRollbackOnly();
              });
      assertThat(grants.recipientIds(id.value())).containsExactly(recipient);
      assertThat(pg.getNotifications(200)).isNullOrEmpty();
      service.delete(owner, id, updated.getVersion());
      assertThat(pg.getNotifications(5000))
          .extracting(PGNotification::getParameter)
          .containsExactlyInAnyOrder(owner.toString(), recipient.toString());
      assertThat(grants.recipientIds(id.value())).isEmpty();
      assertThat(
              jdbc.sql("select deleted_at is not null from environment where id=?")
                  .param(id.value())
                  .query(Boolean.class)
                  .single())
          .isTrue();
    }
  }

  private Long createOwner(String username) {
    Long id = TestIds.next();
    jdbc.sql(
            "insert into user_account(id, username, password_hash, role) values (:id, :username, 'test', 'USER')")
        .param("id", id)
        .param("username", username)
        .update();
    return id;
  }

  private static EnvironmentCreateDTO create(String name) {
    EnvironmentCreateDTO request = new EnvironmentCreateDTO();
    request.setName(name);
    DaemonConfigDTO config = new DaemonConfigDTO();
    request.setDaemonConfig(config);
    return request;
  }

  private static EnvironmentUpdateDTO update(long version) {
    EnvironmentUpdateDTO request = new EnvironmentUpdateDTO();
    request.setExpectedVersion(version);
    request.setDaemonConfig(new DaemonConfigDTO());
    return request;
  }

  /** Independent PostgreSQL observer for the delete-specific commit-only topic. */
  private static final class DeletedTopicListener implements AutoCloseable {
    private final Connection connection;
    private final PGConnection notifications;

    DeletedTopicListener() throws SQLException {
      connection = PostgresSchemaSupport.newConnection();
      connection.setAutoCommit(true);
      notifications = connection.unwrap(PGConnection.class);
      try (Statement statement = connection.createStatement()) {
        statement.execute("listen " + EnvironmentChangeNotifier.DELETED_TOPIC);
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
            assertThat(notification.getName()).isEqualTo(EnvironmentChangeNotifier.DELETED_TOPIC);
            payloads.add(notification.getParameter());
          }
        }
        return payloads;
      } catch (SQLException error) {
        throw new IllegalStateException("delete topic observation failed", error);
      }
    }

    @Override
    public void close() throws SQLException {
      connection.close();
    }
  }
}
