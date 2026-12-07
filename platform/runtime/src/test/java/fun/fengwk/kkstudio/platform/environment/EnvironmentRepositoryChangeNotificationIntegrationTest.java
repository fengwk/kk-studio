package fun.fengwk.kkstudio.platform.environment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentDTO;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;

import java.util.UUID;

/**
 * environment 注册行的 Java 通知契约：每次真实 insert/update/delete 在同一事务内发布 {@code environment_changed}。
 *
 * <p>测试基座直接使用独立 LISTEN 连接观测：仅提交后可见；未提交与回滚不可见；删除级联连接仍由同一 environment 通知覆盖，不需要连接级第二来源。
 */
class EnvironmentRepositoryChangeNotificationIntegrationTest
    extends EnvironmentNotificationTestSupport {

  private static final UUID OWNER_ID = UUID.fromString("44444444-4444-4444-4444-444444444444");

  @BeforeEach
  void insertOwner() {
    jdbcTemplate.update(
        "insert into studio_user(id, username, password_hash, role) values (?, 'notification-owner', 'test', 'USER')",
        OWNER_ID);
  }

  @Autowired private EnvironmentService environmentService;
  @Autowired private EnvironmentRepository environmentRepository;
  @Autowired private EnvironmentRegistry environmentRegistry;
  @Autowired private EnvironmentChangeNotifier notifier;

  /** 测试意图：Environment 行写入只在事务提交后投递一次；未提交与回滚都不投递，CAS 更新与删除同样投递。 */
  @Test
  void environmentRowWritesNotifyOnlyAfterCommit() throws Exception {
    try (EnvironmentChannelListener listener = listen()) {
      TransactionTemplate transaction = new TransactionTemplate(transactionManager);

      EnvironmentDTO[] created = new EnvironmentDTO[1];
      transaction.executeWithoutResult(
          status -> {
            created[0] = environmentService.create(OWNER_ID, createDto("notify-commit"));
            // 同一事务内尚未提交：独立观察者必须看不到任何提示。
            listener.assertSilent();
          });
      listener.assertNotification(created[0].getId());

      // 回滚不得留下通知，也不得留下行。
      transaction.executeWithoutResult(
          status -> {
            environmentService.create(OWNER_ID, createDto("notify-rollback"));
            status.setRollbackOnly();
          });
      listener.assertSilent();
      assertEquals(0, countEnvironments("notify-rollback"));

      // Bind redemption changes the persisted registration credential in the transaction.
      EnvironmentId environmentId = EnvironmentId.parse(created[0].getId());
      var bindCode =
          environmentService.issueBindCode(OWNER_ID, environmentId, created[0].getVersion());
      var bound =
          environmentService.redeemBindCode(created[0].getId(), bindCode.getCode()).orElseThrow();
      listener.assertNotification(created[0].getId());

      EnvironmentDTO archived =
          environmentService.archive(OWNER_ID, environmentId, created[0].getVersion() + 1);
      listener.assertNotification(created[0].getId());

      transaction.executeWithoutResult(
          status -> {
            environmentService.delete(OWNER_ID, environmentId, archived.getVersion());
            listener.assertSilent();
          });
      listener.assertNotification(created[0].getId());
      assertNull(environmentRepository.getById(UUID.fromString(bound.getEnvironmentId())));
    }
  }

  /** 测试意图：写方法在执行 SQL 前校验外层真实事务；无事务调用必须拒绝，数据与 version 都不变且观察者静默。 */
  @Test
  void repositoryWritesRequireAnOuterTransaction() throws Exception {
    UUID seededId = seedEnvironment("require-tx-seeded", "require-tx-token", 7);
    try (EnvironmentChannelListener listener = listen()) {
      Environment created = new Environment();
      created.setId(UUID.randomUUID());
      created.setOwnerUserId(OWNER_ID);
      created.setName("require-tx-created");
      created.setRegistrationTokenHash(RegistrationTokens.hash("require-tx-created-token"));
      assertThrows(IllegalStateException.class, () -> environmentRepository.create(created));
      assertNull(environmentRepository.getById(created.getId()));
      listener.assertSilent();

      Environment update = environmentRepository.getById(seededId);
      update.setRegistrationTokenHash(RegistrationTokens.hash("require-tx-rotated"));
      assertThrows(IllegalStateException.class, () -> environmentRepository.updateById(update, 7));
      Environment unchanged = environmentRepository.getById(seededId);
      assertEquals(7, unchanged.getVersion());
      assertEquals(
          RegistrationTokens.hash("require-tx-token"), unchanged.getRegistrationTokenHash());
      listener.assertSilent();

      assertThrows(
          IllegalStateException.class,
          () -> environmentRepository.deleteById(OWNER_ID, seededId, 7));
      Environment stillPresent = environmentRepository.getById(seededId);
      assertNotNull(stillPresent);
      assertEquals(7, stillPresent.getVersion());
      listener.assertSilent();
    }
  }

  /** 测试意图：发布失败时，真实 mapper 写入必须随外层事务回滚，不留下已写事实。 */
  @Test
  void notificationFailureRollsBackTheRepositoryWrite() throws Exception {
    UUID seededId = seedEnvironment("notify-failure-seeded", "notify-failure-token", 7);
    try (EnvironmentChannelListener listener = listen()) {
      EnvironmentChangeNotifier failingNotifier = mock(EnvironmentChangeNotifier.class);
      doThrow(new DataAccessResourceFailureException("environment notification unavailable"))
          .when(failingNotifier)
          .environmentChanged(any());
      EnvironmentRepository failingRepository =
          new EnvironmentRepository(JdbcClient.create(jdbcTemplate), failingNotifier);
      TransactionTemplate transaction = new TransactionTemplate(transactionManager);

      Environment created = new Environment();
      created.setId(UUID.randomUUID());
      created.setOwnerUserId(OWNER_ID);
      created.setName("notify-failure-created");
      created.setDaemonConfig(daemonConfig());
      created.setRegistrationTokenHash(RegistrationTokens.hash("notify-failure-created-token"));
      assertThrows(
          DataAccessResourceFailureException.class,
          () -> transaction.executeWithoutResult(status -> failingRepository.create(created)));
      assertNull(environmentRepository.getById(created.getId()));
      listener.assertSilent();

      Environment update = environmentRepository.getById(seededId);
      update.setRegistrationTokenHash(RegistrationTokens.hash("notify-failure-rotated"));
      assertThrows(
          DataAccessResourceFailureException.class,
          () ->
              transaction.executeWithoutResult(
                  status -> failingRepository.updateById(update, update.getVersion())));
      Environment unchanged = environmentRepository.getById(seededId);
      assertEquals(7, unchanged.getVersion());
      assertEquals(
          RegistrationTokens.hash("notify-failure-token"), unchanged.getRegistrationTokenHash());
      listener.assertSilent();
    }
  }

  /** 测试意图：CAS 未命中（0 行）保持静默且不改数据，只有真实写入才投递。 */
  @Test
  void casMissStaysSilentAndPreservesData() throws Exception {
    UUID seededId = seedEnvironment("cas-miss-seeded", "cas-miss-token", 7);
    try (EnvironmentChannelListener listener = listen()) {
      TransactionTemplate transaction = new TransactionTemplate(transactionManager);

      Environment update = environmentRepository.getById(seededId);
      update.setRegistrationTokenHash(RegistrationTokens.hash("cas-miss-rotated"));
      boolean updated = transaction.execute(status -> environmentRepository.updateById(update, 6));
      assertFalse(updated);
      listener.assertSilent();
      Environment unchanged = environmentRepository.getById(seededId);
      assertEquals(7, unchanged.getVersion());
      assertEquals(RegistrationTokens.hash("cas-miss-token"), unchanged.getRegistrationTokenHash());

      boolean deleted =
          transaction.execute(status -> environmentRepository.deleteById(OWNER_ID, seededId, 6));
      assertFalse(deleted);
      listener.assertSilent();
      assertNotNull(environmentRepository.getById(seededId));
    }
  }

  /** 测试意图：删除级联清理过期连接行时只发布一次 environment 变更通知。 */
  @Test
  void cascadedConnectionDeleteIsCoveredByTheSameEnvironmentNotification() throws Exception {
    try (EnvironmentChannelListener listener = listen()) {
      EnvironmentDTO created = environmentService.create(OWNER_ID, createDto("notify-cascade"));
      listener.assertNotification(created.getId());

      EnvironmentId environmentId = EnvironmentId.parse(created.getId());
      insertExpiredConnection(environmentId.value());
      listener.assertSilent();

      EnvironmentDTO archived =
          environmentService.archive(OWNER_ID, environmentId, created.getVersion());
      listener.assertNotification(created.getId());

      // The expired lease must still exist immediately before hard delete to exercise the cascade.
      assertTrue(connectionRowExists(environmentId.value()));
      environmentService.delete(OWNER_ID, environmentId, archived.getVersion());
      listener.assertNotification(created.getId());
      assertFalse(connectionRowExists(environmentId.value()));
      assertTrue(environmentRegistry.find(environmentId).isEmpty());
      assertEquals(0, countEnvironments("notify-cascade"));
    }
  }

  /** 测试意图：脱离写事务使用 notifier 必须拒绝，避免 autocommit 提前发出信号。 */
  @Test
  void environmentNotifierRequiresTransaction() {
    assertThrows(IllegalStateException.class, () -> notifier.environmentChanged(UUID.randomUUID()));
  }

  private static EnvironmentCreateDTO createDto(String name) {
    EnvironmentCreateDTO dto = new EnvironmentCreateDTO();
    dto.setName(name);
    dto.setDaemonConfig(daemonConfig());
    return dto;
  }

  /** 用固定 version 播种一行 environment，使拒绝与 CAS 未命中路径可以观测 version 是否被改写。 */
  private UUID seedEnvironment(String name, String token, long version) {
    UUID id = UUID.randomUUID();
    jdbcTemplate.update(
        "insert into environment (id, owner_user_id, name, note, registration_token_hash, daemon_config, version)"
            + " values (?, ?, ?, null, encode(sha256(convert_to(?, 'UTF8')), 'hex'),"
            + " '{\"bashExecutable\":null,"
            + "\"lsp\":null,\"proxyUrl\":null}'::jsonb, ?)",
        id,
        OWNER_ID,
        name,
        token,
        version);
    return id;
  }

  private static DaemonConfigDTO daemonConfig() {
    DaemonConfigDTO config = new DaemonConfigDTO();
    config.setProxyUrl("http://127.0.0.1:7890");
    return config;
  }

  /**
   * Seed an expired row to test the FK cascade without exercising unrelated handshake admission.
   */
  private void insertExpiredConnection(UUID environmentId) {
    jdbcTemplate.update(
        """
        insert into environment_connection (
            environment_id, owner_node_id, lease_token, daemon_instance_id, route_generation,
            daemon_public_key, status, ready_metadata, recent_events, last_seen_at, lease_until
        ) values (?, ?, ?, ?, ?, decode(repeat('00', 32), 'hex'), 'CONNECTING', null, '[]'::jsonb,
            statement_timestamp() - interval '100 seconds', statement_timestamp() - interval '1 second')
        """,
        environmentId,
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID());
  }

  private boolean connectionRowExists(UUID environmentId) {
    return Boolean.TRUE.equals(
        jdbcTemplate.queryForObject(
            "select exists (select 1 from environment_connection where environment_id = ?)",
            Boolean.class,
            environmentId));
  }

  private int countEnvironments(String name) {
    Integer count =
        jdbcTemplate.queryForObject(
            "select count(1) from environment where name = ?", Integer.class, name);
    return count == null ? 0 : count;
  }
}
