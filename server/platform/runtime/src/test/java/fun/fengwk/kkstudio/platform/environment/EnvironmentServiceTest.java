package fun.fengwk.kkstudio.platform.environment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityRegistry;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonLocalAgentConfiguration;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentConfigurationProblemDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentEventDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentEventLevel;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentEventType;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentStatus;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSummaryStatus;
import fun.fengwk.kkstudio.platform.environment.gateway.EnvironmentDaemonGateway;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentEvent;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.LiveEnvironmentStatus;
import fun.fengwk.kkstudio.platform.environment.registry.RegistrationTokens;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

class EnvironmentServiceTest {

  private static final UUID ENV_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID OWNER_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
  private static final Instant NOW = Instant.parse("2026-07-26T00:00:00Z");
  private static final Clock CLOCK =
      new Clock() {
        @Override
        public ZoneId getZone() {
          return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
          return this;
        }

        @Override
        public Instant instant() {
          return NOW;
        }
      };

  /** 测试意图：Environment 创建只写入 Environment 行，创建时不存在任何已被接受的 READY 宿主 metadata。 */
  @Test
  void createLeavesNoAcceptedHostMetadata() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    when(snapshot.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);

    when(repo.create(any())).thenReturn(true);
    when(repo.findOwned(eq(OWNER_ID), any(), eq(false)))
        .thenAnswer(
            invocation -> {
              Environment env = new Environment();
              env.setId(invocation.getArgument(1));
              env.setOwnerUserId(OWNER_ID);
              env.setName("local-env");
              env.setRegistrationTokenHash(h("secret-token"));
              env.setDaemonConfig(daemonConfig());
              env.setVersion(0L);
              env.setCreatedAt(NOW);
              env.setUpdatedAt(NOW);
              return env;
            });
    when(registry.find(any())).thenReturn(Optional.empty());

    EnvironmentService service =
        new EnvironmentService(
            repo,
            registry,
            snapshot,
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            daemonGateway());

    EnvironmentCreateDTO create = new EnvironmentCreateDTO();
    create.setName("local-env");
    create.setDaemonConfig(daemonConfig());
    EnvironmentDTO card = service.create(OWNER_ID, create);

    assertNotNull(card.getId());
    assertEquals(EnvironmentStatus.OFFLINE, card.getStatus());
    assertNull(card.getOperatingSystem());
    assertNull(card.getTimeZone());
    assertNull(card.getNote());
    assertNull(card.getUserName());
    assertNull(card.getHomeDirectory());
  }

  /** 测试意图：Environment 行创建失败必须向上冒泡，绝不留下半成品。 */
  @Test
  void createPropagatesEnvironmentInsertFailure() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    when(snapshot.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);

    when(repo.create(any())).thenReturn(false);

    EnvironmentService service =
        new EnvironmentService(
            repo,
            registry,
            snapshot,
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            daemonGateway());

    EnvironmentCreateDTO create = new EnvironmentCreateDTO();
    create.setName("local-env");
    create.setDaemonConfig(daemonConfig());
    assertThrows(DomainException.class, () -> service.create(OWNER_ID, create));
  }

  @Test
  void getAndListNeverExposeRegistrationToken() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    when(snapshot.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);

    Environment env = new Environment();
    env.setId(ENV_ID);
    env.setName("local-env");
    env.setNote("Card note");
    env.setRegistrationTokenHash(h("secret-token"));
    env.setDaemonConfig(daemonConfig());
    env.setVersion(0L);
    env.setCreatedAt(NOW);
    env.setUpdatedAt(NOW);

    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(env);
    when(repo.listNewestFirst(OWNER_ID)).thenReturn(List.of(env));

    EnvironmentConnection conn =
        new EnvironmentConnection(
            EnvironmentId.of(ENV_ID),
            UUID.randomUUID(),
            UUID.randomUUID(),
            LiveEnvironmentStatus.READY,
            new DaemonReadyMetadata(
                "1.0.9",
                new DaemonHostInfo(
                    DaemonOperatingSystem.LINUX,
                    "Asia/Shanghai",
                    "dev",
                    "/home/dev",
                    "/tmp/kk-studio",
                    "amd64")),
            List.of(),
            NOW,
            NOW.plusSeconds(60),
            List.of("ide"));

    when(registry.find(EnvironmentId.of(ENV_ID))).thenReturn(Optional.of(conn));

    EnvironmentService service =
        new EnvironmentService(
            repo,
            registry,
            snapshot,
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            daemonGateway());

    EnvironmentDTO single = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));
    assertFalse(single.toString().contains("secret-token"));
    assertFalse(single.toString().contains(h("secret-token")));
    assertEquals(EnvironmentStatus.READY, single.getStatus());
    assertTrue(single.isReady());
    assertEquals(NOW.plusSeconds(60), single.getStatusExpiresAt());
    assertEquals(DaemonOperatingSystem.LINUX, single.getOperatingSystem());
    assertEquals("Asia/Shanghai", single.getTimeZone());
    assertEquals("Card note", single.getNote());
    assertEquals("dev", single.getUserName());
    assertEquals("/home/dev", single.getHomeDirectory());
    assertEquals(
        EnvironmentCapabilityRegistry.names().stream().toList(),
        single.getCapabilities().stream().map(capability -> capability.getName()).toList());
    assertTrue(
        single.getCapabilities().stream()
            .filter(capability -> capability.getName().equals("ide"))
            .findFirst()
            .orElseThrow()
            .isEnabled());
    assertFalse(
        single.getCapabilities().stream()
            .filter(capability -> capability.getName().equals("exec"))
            .findFirst()
            .orElseThrow()
            .isEnabled());
    List<EnvironmentDTO> list = service.list(OWNER_ID);
    assertEquals(1, list.size());
    assertEquals(EnvironmentStatus.READY, list.get(0).getStatus());

    EnvironmentConnection emptySelection =
        new EnvironmentConnection(
            conn.environmentId(),
            conn.ownerNodeId(),
            conn.leaseToken(),
            conn.status(),
            conn.readyMetadata(),
            conn.recentEvents(),
            conn.lastSeenAt(),
            conn.leaseUntil(),
            List.of());
    when(registry.find(EnvironmentId.of(ENV_ID))).thenReturn(Optional.of(emptySelection));
    EnvironmentDTO explicitlyDisabled = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));
    assertEquals(
        EnvironmentCapabilityRegistry.names().size(), explicitlyDisabled.getCapabilities().size());
    assertTrue(
        explicitlyDisabled.getCapabilities().stream()
            .allMatch(capability -> !capability.isEnabled()));

    EnvironmentConnection unknownSelection =
        new EnvironmentConnection(
            conn.environmentId(),
            conn.ownerNodeId(),
            conn.leaseToken(),
            conn.status(),
            conn.readyMetadata(),
            conn.recentEvents(),
            conn.lastSeenAt(),
            conn.leaseUntil(),
            null);
    when(registry.find(EnvironmentId.of(ENV_ID))).thenReturn(Optional.of(unknownSelection));
    EnvironmentDTO pending = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));
    assertTrue(pending.isReady());
    assertTrue(pending.getCapabilities().isEmpty());
  }

  /** 测试意图：从未连接过的 Environment 没有保留的宿主 metadata，Environment 除状态外全部为空。 */
  @Test
  void neverConnectedEnvironmentHasNoHostMetadata() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    when(snapshot.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);

    Environment env = new Environment();
    env.setId(ENV_ID);
    env.setName("local-env");
    env.setRegistrationTokenHash(h("secret-token"));
    env.setDaemonConfig(daemonConfig());
    env.setVersion(0L);
    env.setCreatedAt(NOW);
    env.setUpdatedAt(NOW);
    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(env);
    // 没有任何连接行：Environment 从未连接，无任何已保留事实。
    when(registry.find(EnvironmentId.of(ENV_ID))).thenReturn(Optional.empty());

    EnvironmentService service =
        new EnvironmentService(
            repo,
            registry,
            snapshot,
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            daemonGateway());

    EnvironmentDTO card = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));

    assertEquals(EnvironmentStatus.OFFLINE, card.getStatus());
    assertFalse(card.isReady());
    assertNull(card.getOperatingSystem());
    assertNull(card.getTimeZone());
    assertNull(card.getNote());
    assertNull(card.getUserName());
    assertNull(card.getHomeDirectory());
    assertTrue(card.getCapabilities().isEmpty());
  }

  /**
   * 测试意图：CONNECTING 连接行仍保留最近一次 READY 的宿主 metadata，Environment 直接投影该保留事实而不清空。
   *
   * <p>这是"断线或重新 CONNECTING 不清空 runtime_info"契约在产品投影侧的可观察行为。
   */
  @Test
  void connectingConnectionStillProjectsRetainedHostMetadata() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    when(snapshot.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);

    Environment env = new Environment();
    env.setId(ENV_ID);
    env.setName("local-env");
    env.setNote("Card note");
    env.setRegistrationTokenHash(h("secret-token"));
    env.setDaemonConfig(daemonConfig());
    env.setVersion(0L);
    env.setCreatedAt(NOW);
    env.setUpdatedAt(NOW);
    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(env);

    EnvironmentConnection conn =
        new EnvironmentConnection(
            EnvironmentId.of(ENV_ID),
            UUID.randomUUID(),
            UUID.randomUUID(),
            LiveEnvironmentStatus.CONNECTING,
            new DaemonReadyMetadata(
                "1.0.9",
                new DaemonHostInfo(
                    DaemonOperatingSystem.WSL,
                    "Asia/Shanghai",
                    "dev",
                    "/home/dev",
                    "/tmp/kk-studio",
                    "amd64")),
            List.of(),
            NOW,
            NOW.plusSeconds(60),
            List.of("ide"));
    when(registry.find(EnvironmentId.of(ENV_ID))).thenReturn(Optional.of(conn));

    EnvironmentService service =
        new EnvironmentService(
            repo,
            registry,
            snapshot,
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            daemonGateway());

    EnvironmentDTO card = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));

    assertEquals(EnvironmentStatus.CONNECTING, card.getStatus());
    assertFalse(card.isReady());
    assertTrue(card.getCapabilities().isEmpty());
    assertEquals(DaemonOperatingSystem.WSL, card.getOperatingSystem());
    assertEquals("Asia/Shanghai", card.getTimeZone());
    assertEquals("Card note", card.getNote());
    assertEquals("dev", card.getUserName());
    assertEquals("/home/dev", card.getHomeDirectory());
  }

  private static EnvironmentDaemonGateway daemonGateway() {
    EnvironmentDaemonGateway gateway = mock(EnvironmentDaemonGateway.class);
    EnvironmentDaemonServer server = mock(EnvironmentDaemonServer.class);
    when(gateway.server()).thenReturn(server);
    when(server.runtimeStatus(any())).thenReturn(Optional.empty());
    return gateway;
  }

  private static EnvironmentService service(EnvironmentRepository repo) {
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    when(snapshot.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);
    return new EnvironmentService(
        repo,
        mock(EnvironmentRegistry.class),
        snapshot,
        CLOCK,
        mock(StudioNoiseKeys.class),
        mock(ApplicationEventPublisher.class),
        daemonGateway());
  }

  @Test
  void deleteRejectsOnlineEnvironmentAndDelegatesOfflineDelete() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    when(snapshot.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);
    ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);

    Environment env = environment("token", 0L);
    when(repo.findOwned(OWNER_ID, ENV_ID, true)).thenReturn(env);
    EnvironmentConnection active =
        new EnvironmentConnection(
            EnvironmentId.of(ENV_ID),
            UUID.randomUUID(),
            UUID.randomUUID(),
            LiveEnvironmentStatus.READY,
            new DaemonReadyMetadata(
                "1.0.9",
                new DaemonHostInfo(
                    DaemonOperatingSystem.LINUX,
                    "Asia/Shanghai",
                    "dev",
                    "/home/dev",
                    "/tmp/kk-studio",
                    "amd64")),
            List.of(),
            NOW,
            NOW.plusSeconds(60),
            List.of());
    when(registry.find(EnvironmentId.of(ENV_ID))).thenReturn(Optional.of(active));

    EnvironmentService service =
        new EnvironmentService(
            repo, registry, snapshot, CLOCK, mock(StudioNoiseKeys.class), events, daemonGateway());

    DomainException online =
        assertThrows(
            DomainException.class, () -> service.delete(OWNER_ID, EnvironmentId.of(ENV_ID), 0L));
    assertEquals("ENVIRONMENT_ONLINE", online.reason());
    verify(repo, never()).deleteOrSoftDelete(any(), any(), anyLong());
    verifyNoInteractions(events);

    when(registry.find(EnvironmentId.of(ENV_ID))).thenReturn(Optional.empty());
    doReturn(true).when(repo).deleteOrSoftDelete(OWNER_ID, ENV_ID, 0L);
    service.delete(OWNER_ID, EnvironmentId.of(ENV_ID), 0L);
    verify(repo).deleteOrSoftDelete(OWNER_ID, ENV_ID, 0L);
    verify(events)
        .publishEvent(
            new PlatformAccessRevokedEvent.AssetUnavailable(
                AssetType.ENVIRONMENT, ENV_ID, OWNER_ID));
  }

  /**
   * 测试意图：Environment 不内嵌历史事件；有历史 WARN 且当前 READY 时只暴露当前 READY 状态，而完整历史（历史 WARN 与后续 READY）仍由 events
   * 端点按时间正序保留，不以删除事件让卡片干净。
   */
  @Test
  void cardExposesCurrentStatusOnlyWhileEventsRetainHistory() throws Exception {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    when(snapshot.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);

    Environment env = new Environment();
    env.setId(ENV_ID);
    env.setName("local-env");
    env.setDaemonConfig(daemonConfig());
    env.setVersion(0L);
    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(env);

    List<EnvironmentEvent> history =
        List.of(
            new EnvironmentEvent(
                NOW,
                EnvironmentEventLevel.WARN,
                EnvironmentEventType.DISCONNECTED,
                "daemon connection lost"),
            new EnvironmentEvent(
                NOW.plusSeconds(1),
                EnvironmentEventLevel.INFO,
                EnvironmentEventType.READY,
                "environment ready"));
    when(registry.find(EnvironmentId.of(ENV_ID))).thenReturn(Optional.of(connection(history)));

    EnvironmentService service =
        new EnvironmentService(
            repo,
            registry,
            snapshot,
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            daemonGateway());

    EnvironmentDTO card = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));
    // 卡片只投影当前连接状态，且序列化后不含任何历史事件字段。
    assertEquals(EnvironmentStatus.READY, card.getStatus());
    assertTrue(card.isReady());
    ObjectMapper mapper = JsonMapper.builder().build();
    JsonNode json = mapper.readTree(mapper.writeValueAsString(card));
    assertFalse(json.has("lastEvent"));

    // 历史事件仍按时间正序完整保留，供管理 Events 展示。
    List<EnvironmentEventDTO> events = service.listEvents(OWNER_ID, EnvironmentId.of(ENV_ID));
    assertEquals(2, events.size());
    assertEquals(EnvironmentEventType.DISCONNECTED, events.get(0).getType());
    assertEquals(EnvironmentEventLevel.WARN, events.get(0).getLevel());
    assertEquals(EnvironmentEventType.READY, events.get(1).getType());
  }

  /** Only the owner-scoped card exposes stable, de-identified capability configuration failures. */
  @Test
  void ownerEnvironmentCardProjectsCapabilityConfigurationProblems() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);
    EnvironmentDaemonGateway gateway = mock(EnvironmentDaemonGateway.class);
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    when(snapshot.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);

    Environment env = new Environment();
    env.setId(ENV_ID);
    env.setName("local-env");
    env.setDaemonConfig(daemonConfig());
    env.setVersion(0L);
    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(env);
    EnvironmentConnection connection = connection(List.of());
    EnvironmentConfigurationProblemDTO problem = new EnvironmentConfigurationProblemDTO();
    problem.setCapability("lsp");
    problem.setVersion(8L);
    problem.setCode("INVALID_LSP_COMMAND");
    problem.setField("lsp.servers.go.command");
    when(registry.find(EnvironmentId.of(ENV_ID)))
        .thenReturn(
            Optional.of(
                new EnvironmentConnection(
                    connection.environmentId(),
                    connection.ownerNodeId(),
                    connection.leaseToken(),
                    connection.status(),
                    connection.readyMetadata(),
                    connection.recentEvents(),
                    connection.lastSeenAt(),
                    connection.leaseUntil(),
                    connection.enabledCapabilities(),
                    List.of(problem))));
    EnvironmentService service =
        new EnvironmentService(
            repo,
            registry,
            snapshot,
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            gateway);

    EnvironmentDTO card = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));

    assertEquals(1, card.getConfigurationProblems().size());
    assertEquals("lsp", card.getConfigurationProblems().get(0).getCapability());
    assertEquals(8L, card.getConfigurationProblems().get(0).getVersion());
    assertEquals("INVALID_LSP_COMMAND", card.getConfigurationProblems().get(0).getCode());
    assertEquals("lsp.servers.go.command", card.getConfigurationProblems().get(0).getField());
    assertThrows(
        DomainException.class, () -> service.get(UUID.randomUUID(), EnvironmentId.of(ENV_ID)));
    verifyNoInteractions(gateway);
  }

  /** 测试意图：事件端点按时间正序返回同一连接行的保留事件窗口，未知 Environment 抛 404 语义错误。 */
  @Test
  void listEventsReturnsChronologicalWindow() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    when(snapshot.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);

    Environment env = new Environment();
    env.setId(ENV_ID);
    env.setName("local-env");
    env.setVersion(0L);
    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(env);

    when(registry.find(EnvironmentId.of(ENV_ID)))
        .thenReturn(
            Optional.of(
                connection(
                    List.of(
                        new EnvironmentEvent(
                            NOW,
                            EnvironmentEventLevel.INFO,
                            EnvironmentEventType.CONNECTING,
                            "daemon connection accepted"),
                        new EnvironmentEvent(
                            NOW.plusSeconds(1),
                            EnvironmentEventLevel.WARN,
                            EnvironmentEventType.DISCONNECTED,
                            "daemon connection lost")))));

    EnvironmentService service =
        new EnvironmentService(
            repo,
            registry,
            snapshot,
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            daemonGateway());

    List<EnvironmentEventDTO> events = service.listEvents(OWNER_ID, EnvironmentId.of(ENV_ID));
    assertEquals(2, events.size());
    assertEquals(EnvironmentEventType.CONNECTING, events.get(0).getType());
    assertEquals(EnvironmentEventType.DISCONNECTED, events.get(1).getType());
    assertEquals(NOW, events.get(0).getOccurredAt());

    // 从未连接过（无连接行）的 Environment 事件窗口为空，而不是错误。
    when(registry.find(EnvironmentId.of(ENV_ID))).thenReturn(Optional.empty());
    assertEquals(List.of(), service.listEvents(OWNER_ID, EnvironmentId.of(ENV_ID)));

    // 未知 Environment 与详情查询一样是 404 语义错误。
    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(null);
    assertThrows(
        DomainException.class, () -> service.listEvents(OWNER_ID, EnvironmentId.of(ENV_ID)));
  }

  /** 意图：保存阶段拒绝协议不可下发的并发上限，且不持久化无效配置。 */
  @Test
  void createRejectsLocalAgentConcurrencyAboveProtocolLimitBeforePersistence() {
    EnvironmentRepository repository = mock(EnvironmentRepository.class);
    EnvironmentService service =
        new EnvironmentService(
            repository,
            mock(EnvironmentRegistry.class),
            mock(SystemSettingsSnapshot.class),
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            daemonGateway());
    DaemonConfigDTO config = daemonConfig();
    DaemonLocalAgentConfiguration localAgent = new DaemonLocalAgentConfiguration();
    localAgent.setMaxConcurrentSessions(129);
    config.setLocalAgent(localAgent);
    EnvironmentCreateDTO request = new EnvironmentCreateDTO();
    request.setName("new-environment");
    request.setDaemonConfig(config);

    assertThrows(DomainException.class, () -> service.create(OWNER_ID, request));
    verify(repository, never()).create(any());
  }

  /** 意图：CRUD 与配置同步共用的静态校验覆盖全部拒绝分支。 */
  @Test
  void staticValidatorsRejectEveryInvalidShape() {
    for (String invalid : new String[] {null, "", "   ", " x", "x ", "a/b", "x".repeat(65)}) {
      assertThrows(DomainException.class, () -> EnvironmentService.validateName(invalid));
    }
    assertEquals("ok", EnvironmentService.validateName("ok"));
    assertNull(EnvironmentService.validateNote(null));
    assertNull(EnvironmentService.validateNote("   "));
    assertEquals("Card note", EnvironmentService.validateNote("  Card note  "));
    assertThrows(DomainException.class, () -> EnvironmentService.validateNote("bad\nnote"));
    assertThrows(DomainException.class, () -> EnvironmentService.validateNote("x".repeat(513)));
    assertThrows(DomainException.class, () -> EnvironmentService.validateDaemonConfig(null));
    assertEquals(
        "http://127.0.0.1:7890",
        EnvironmentService.validateDaemonConfig(daemonConfig()).getProxyUrl());
  }

  /** 意图：create 拒绝 null 请求与重名，并把并发唯一约束竞争映射为重复错误。 */
  @Test
  void createValidatesRequestAndMapsDuplicateConstraints() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    when(snapshot.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);
    EnvironmentService service =
        new EnvironmentService(
            repo,
            mock(EnvironmentRegistry.class),
            snapshot,
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            daemonGateway());

    assertThrows(DomainException.class, () -> service.create(OWNER_ID, null));

    EnvironmentCreateDTO duplicate = new EnvironmentCreateDTO();
    duplicate.setName("dup");
    duplicate.setDaemonConfig(daemonConfig());
    assertThrows(DomainException.class, () -> service.create(OWNER_ID, duplicate));

    when(repo.create(any())).thenThrow(new DuplicateKeyException("dup"));
    EnvironmentCreateDTO fresh = new EnvironmentCreateDTO();
    fresh.setName("fresh");
    fresh.setDaemonConfig(daemonConfig());
    assertThrows(DomainException.class, () -> service.create(OWNER_ID, fresh));
  }

  /** 意图：详情查询未知 id 必须 404。 */
  @Test
  void getUnknownEnvironmentThrowsNotFound() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentService service =
        new EnvironmentService(
            repo,
            mock(EnvironmentRegistry.class),
            mock(SystemSettingsSnapshot.class),
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            daemonGateway());

    assertThrows(DomainException.class, () -> service.get(OWNER_ID, EnvironmentId.of(ENV_ID)));
  }

  /** Delete rejects missing or stale rows, active connections, and database reference conflicts. */
  @Test
  void deleteFailurePaths() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);
    EnvironmentService service =
        new EnvironmentService(
            repo,
            registry,
            mock(SystemSettingsSnapshot.class),
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            daemonGateway());

    assertThrows(
        DomainException.class, () -> service.delete(OWNER_ID, EnvironmentId.of(ENV_ID), 0L));

    when(repo.findOwned(OWNER_ID, ENV_ID, true)).thenReturn(environment("token", 2L));
    assertThrows(
        DomainException.class, () -> service.delete(OWNER_ID, EnvironmentId.of(ENV_ID), 0L));
  }

  /** 测试意图：租约/心跳窗口已过期的连接用同一时钟派生为 OFFLINE，不对外暴露可用能力。 */
  @Test
  void expiredConnectionReadsAsOfflineWithoutUsableCapabilities() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    when(snapshot.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);
    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(environment("token", 0L));
    when(registry.find(EnvironmentId.of(ENV_ID)))
        .thenReturn(
            Optional.of(
                new EnvironmentConnection(
                    EnvironmentId.of(ENV_ID),
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    LiveEnvironmentStatus.READY,
                    new DaemonReadyMetadata(
                        "1.0.9",
                        new DaemonHostInfo(
                            DaemonOperatingSystem.LINUX,
                            "UTC",
                            "dev",
                            "/home/dev",
                            "/tmp/kk-studio",
                            "amd64")),
                    List.of(),
                    NOW.minusSeconds(120),
                    NOW.minusSeconds(60),
                    List.of("ide"))));

    EnvironmentService service =
        new EnvironmentService(
            repo,
            registry,
            snapshot,
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            daemonGateway());

    EnvironmentDTO card = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));

    assertEquals(EnvironmentStatus.OFFLINE, card.getStatus());
    assertFalse(card.isReady());
    assertNull(card.getStatusExpiresAt(), "失效连接没有未来的状态截止时间");
    assertTrue(card.getCapabilities().isEmpty(), "过期连接的能力不得再当作可用");
    assertEquals(
        EnvironmentSummaryStatus.offline(), service.summaryStatus(EnvironmentId.of(ENV_ID)));
  }

  /** 测试意图：statusExpiresAt 是租约与心跳窗口两个上界中更早者；未过期的 CONNECTING 同样给出截止时间。 */
  @Test
  void statusExpiresAtFollowsTheEarlierOfLeaseAndHeartbeatWindow() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    when(snapshot.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);
    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(environment("token", 0L));

    EnvironmentService service =
        new EnvironmentService(
            repo,
            registry,
            snapshot,
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            daemonGateway());

    // 心跳窗口（默认 60s）先到：截止时间取 lastSeen + heartbeatTimeout，而不是更晚的租约。
    when(registry.find(EnvironmentId.of(ENV_ID)))
        .thenReturn(
            Optional.of(connectionAt(LiveEnvironmentStatus.READY, NOW, NOW.plusSeconds(300))));
    EnvironmentDTO heartbeatBound = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));
    assertEquals(EnvironmentStatus.READY, heartbeatBound.getStatus());
    assertEquals(NOW.plusSeconds(60), heartbeatBound.getStatusExpiresAt());
    assertEquals(
        new EnvironmentSummaryStatus(EnvironmentStatus.READY, true, NOW.plusSeconds(60)),
        service.summaryStatus(EnvironmentId.of(ENV_ID)));

    // 租约先到：截止时间取 leaseUntil。
    when(registry.find(EnvironmentId.of(ENV_ID)))
        .thenReturn(
            Optional.of(connectionAt(LiveEnvironmentStatus.READY, NOW, NOW.plusSeconds(10))));
    EnvironmentDTO leaseBound = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));
    assertEquals(NOW.plusSeconds(10), leaseBound.getStatusExpiresAt());

    // 未过期的 CONNECTING 也必须给出截止时间：否则一个永远不 READY 的连接会让浏览器无限期保留旧状态。
    when(registry.find(EnvironmentId.of(ENV_ID)))
        .thenReturn(
            Optional.of(connectionAt(LiveEnvironmentStatus.CONNECTING, NOW, NOW.plusSeconds(30))));
    EnvironmentDTO connecting = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));
    assertEquals(EnvironmentStatus.CONNECTING, connecting.getStatus());
    assertEquals(NOW.plusSeconds(30), connecting.getStatusExpiresAt());
    assertEquals(
        new EnvironmentSummaryStatus(EnvironmentStatus.CONNECTING, false, NOW.plusSeconds(30)),
        service.summaryStatus(EnvironmentId.of(ENV_ID)));
  }

  private static String h(String token) {
    return RegistrationTokens.hash(token);
  }

  private static DaemonConfigDTO daemonConfig() {
    DaemonConfigDTO config = new DaemonConfigDTO();
    config.setProxyUrl("http://127.0.0.1:7890");
    return config;
  }

  /** 从脚本中找出摘要与 {@code hash} 相符的明文凭证（UUID 形态）。 */
  private static String tokenFor(String hash, String script) {
    Matcher matcher =
        Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
            .matcher(script);
    while (matcher.find()) {
      if (h(matcher.group()).equals(hash)) {
        return matcher.group();
      }
    }
    throw new AssertionError("script does not carry the issued token");
  }

  private static Environment environment(String registrationToken, long version) {
    Environment env = new Environment();
    env.setId(ENV_ID);
    env.setName("local-env");
    env.setRegistrationTokenHash(h(registrationToken));
    env.setDaemonConfig(daemonConfig());
    env.setVersion(version);
    env.setCreatedAt(NOW);
    env.setUpdatedAt(NOW);
    return env;
  }

  private static EnvironmentConnection connection(List<EnvironmentEvent> events) {
    return new EnvironmentConnection(
        EnvironmentId.of(ENV_ID),
        UUID.randomUUID(),
        UUID.randomUUID(),
        LiveEnvironmentStatus.READY,
        new DaemonReadyMetadata(
            "1.0.9",
            new DaemonHostInfo(
                DaemonOperatingSystem.LINUX,
                "Asia/Shanghai",
                "dev",
                "/home/dev",
                "/tmp/kk-studio",
                "amd64")),
        events,
        NOW,
        NOW.plusSeconds(60),
        List.of());
  }

  private static EnvironmentConnection connectionAt(
      LiveEnvironmentStatus status, Instant lastSeenAt, Instant leaseUntil) {
    return new EnvironmentConnection(
        EnvironmentId.of(ENV_ID),
        UUID.randomUUID(),
        UUID.randomUUID(),
        status,
        new DaemonReadyMetadata(
            "1.0.9",
            new DaemonHostInfo(
                DaemonOperatingSystem.LINUX,
                "Asia/Shanghai",
                "dev",
                "/home/dev",
                "/tmp/kk-studio",
                "amd64")),
        List.of(),
        lastSeenAt,
        leaseUntil,
        List.of());
  }
}
