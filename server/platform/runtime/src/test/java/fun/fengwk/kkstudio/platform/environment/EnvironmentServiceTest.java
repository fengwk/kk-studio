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
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityRegistry;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.environment.config.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonLocalAgentConfiguration;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentEventDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentStatus;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSummaryStatus;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateDTO;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConfigurationProblem;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentEvent;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentEventLevel;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentEventType;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.LiveEnvironmentStatus;
import fun.fengwk.kkstudio.platform.environment.registry.RegistrationTokens;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

class EnvironmentServiceTest {
  @Test
  void bindingReturnsDeploymentOnlyForSuccessfulCanonicalRedemption() {
    var repo = mock(EnvironmentRepository.class);
    var keys = mock(StudioNoiseKeys.class);
    var service =
        new EnvironmentService(
            repo,
            mock(EnvironmentRegistry.class),
            CLOCK,
            keys,
            mock(ApplicationEventPublisher.class),
            TestIds.generator());
    var code = RegistrationTokens.generate();
    for (String invalid : List.of("0", "-1", "0123", "+123", "9223372036854775808")) {
      assertTrue(service.redeemBindCode(invalid, code).isEmpty());
    }
    verifyNoInteractions(repo, keys);
    assertTrue(service.redeemBindCode("123", code).isEmpty());
    verifyNoInteractions(keys);
    var deployment = UUID.randomUUID();
    when(keys.deploymentId()).thenReturn(deployment);
    when(keys.publicKey()).thenReturn(new byte[32]);
    when(repo.redeemBindCode(eq(123L), eq(RegistrationTokens.hash(code)), any()))
        .thenReturn(Optional.of("host"));
    var response = service.redeemBindCode("123", code).orElseThrow();
    assertEquals("123", response.getEnvironmentId());
    assertEquals(deployment.toString(), response.getDeploymentId());
  }

  private static final Long ENV_ID = TestIds.id(129);
  private static final Long OWNER_ID = TestIds.id(130);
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

    when(repo.create(any())).thenReturn(true);
    when(repo.findOwned(eq(OWNER_ID), any(), eq(false)))
        .thenAnswer(
            invocation -> {
              Environment env = new Environment();
              env.setId(invocation.getArgument(1));
              env.setOwnerUserId(OWNER_ID);
              env.setName("local-env");
              env.setRegistrationTokenHash(h("secret-token"));
              env.setConfigJson(DaemonConfigCodec.write(daemonConfig()));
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
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());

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

    when(repo.create(any())).thenReturn(false);

    EnvironmentService service =
        new EnvironmentService(
            repo,
            registry,
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());

    EnvironmentCreateDTO create = new EnvironmentCreateDTO();
    create.setName("local-env");
    create.setDaemonConfig(daemonConfig());
    assertThrows(DomainException.class, () -> service.create(OWNER_ID, create));
  }

  @Test
  void getAndListNeverExposeRegistrationToken() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);

    Environment env = new Environment();
    env.setId(ENV_ID);
    env.setName("local-env");
    env.setNote("Card note");
    env.setRegistrationTokenHash(h("secret-token"));
    env.setConfigJson(DaemonConfigCodec.write(daemonConfig()));
    env.setVersion(0L);
    env.setCreatedAt(NOW);
    env.setUpdatedAt(NOW);

    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(env);
    when(repo.listNewestFirst(OWNER_ID)).thenReturn(List.of(env));

    EnvironmentConnection conn =
        new EnvironmentConnection(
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
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());

    EnvironmentDTO single = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));
    assertFalse(single.toString().contains("secret-token"));
    assertFalse(single.toString().contains(h("secret-token")));
    assertEquals(EnvironmentStatus.READY, single.getStatus());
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
    assertEquals(EnvironmentStatus.READY, pending.getStatus());
    assertTrue(pending.getCapabilities().isEmpty());
  }

  /** 测试意图：从未连接过的 Environment 没有保留的宿主 metadata，Environment 除状态外全部为空。 */
  @Test
  void neverConnectedEnvironmentHasNoHostMetadata() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);

    Environment env = new Environment();
    env.setId(ENV_ID);
    env.setName("local-env");
    env.setRegistrationTokenHash(h("secret-token"));
    env.setConfigJson(DaemonConfigCodec.write(daemonConfig()));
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
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());

    EnvironmentDTO card = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));

    assertEquals(EnvironmentStatus.OFFLINE, card.getStatus());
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

    Environment env = new Environment();
    env.setId(ENV_ID);
    env.setName("local-env");
    env.setNote("Card note");
    env.setRegistrationTokenHash(h("secret-token"));
    env.setConfigJson(DaemonConfigCodec.write(daemonConfig()));
    env.setVersion(0L);
    env.setCreatedAt(NOW);
    env.setUpdatedAt(NOW);
    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(env);

    EnvironmentConnection conn =
        new EnvironmentConnection(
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
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());

    EnvironmentDTO card = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));

    assertEquals(EnvironmentStatus.CONNECTING, card.getStatus());
    assertTrue(card.getCapabilities().isEmpty());
    assertEquals(DaemonOperatingSystem.WSL, card.getOperatingSystem());
    assertEquals("Asia/Shanghai", card.getTimeZone());
    assertEquals("Card note", card.getNote());
    assertEquals("dev", card.getUserName());
    assertEquals("/home/dev", card.getHomeDirectory());
  }

  @Test
  void deleteRejectsOnlineEnvironmentAndDelegatesOfflineDelete() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);
    ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);

    Environment env = environment("token", 0L);
    when(repo.findOwned(OWNER_ID, ENV_ID, true)).thenReturn(env);
    EnvironmentConnection active =
        new EnvironmentConnection(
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
            repo, registry, CLOCK, mock(StudioNoiseKeys.class), events, TestIds.generator());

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

    Environment env = new Environment();
    env.setId(ENV_ID);
    env.setName("local-env");
    env.setConfigJson(DaemonConfigCodec.write(daemonConfig()));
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
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());

    EnvironmentDTO card = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));
    // 卡片只投影当前连接状态；历史事件由单独的接口返回。
    assertEquals(EnvironmentStatus.READY, card.getStatus());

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

    Environment env = new Environment();
    env.setId(ENV_ID);
    env.setName("local-env");
    env.setConfigJson(DaemonConfigCodec.write(daemonConfig()));
    env.setVersion(0L);
    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(env);
    EnvironmentConnection connection = connection(List.of());
    EnvironmentConfigurationProblem problem =
        new EnvironmentConfigurationProblem(
            "lsp", 8L, "INVALID_LSP_COMMAND", "lsp.servers.go.command");
    when(registry.find(EnvironmentId.of(ENV_ID)))
        .thenReturn(
            Optional.of(
                new EnvironmentConnection(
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
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());

    EnvironmentDTO card = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));

    assertEquals(1, card.getConfigurationProblems().size());
    assertEquals("lsp", card.getConfigurationProblems().get(0).getCapability());
    assertEquals(8L, card.getConfigurationProblems().get(0).getVersion());
    assertEquals("INVALID_LSP_COMMAND", card.getConfigurationProblems().get(0).getCode());
    assertEquals("lsp.servers.go.command", card.getConfigurationProblems().get(0).getField());
    assertThrows(
        DomainException.class, () -> service.get(TestIds.next(), EnvironmentId.of(ENV_ID)));
  }

  /** 测试意图：事件端点按时间正序返回同一连接行的保留事件窗口，未知 Environment 抛 404 语义错误。 */
  @Test
  void listEventsReturnsChronologicalWindow() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);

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
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());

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
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());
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
    EnvironmentService service =
        new EnvironmentService(
            repo,
            mock(EnvironmentRegistry.class),
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());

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
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());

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
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());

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
    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(environment("token", 0L));
    when(registry.find(EnvironmentId.of(ENV_ID)))
        .thenReturn(
            Optional.of(
                new EnvironmentConnection(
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
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());

    EnvironmentDTO card = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));

    assertEquals(EnvironmentStatus.OFFLINE, card.getStatus());
    assertNull(card.getStatusExpiresAt(), "失效连接没有未来的状态截止时间");
    assertTrue(card.getCapabilities().isEmpty(), "过期连接的能力不得再当作可用");
    assertEquals(
        EnvironmentSummaryStatus.offline(), service.summaryStatus(EnvironmentId.of(ENV_ID)));
  }

  /** 测试意图：statusExpiresAt 取租约截止时间 leaseUntil；未过期的 CONNECTING 同样给出租约截止时间。 */
  @Test
  void statusExpiresAtFollowsLeaseUntil() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);
    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(environment("token", 0L));

    EnvironmentService service =
        new EnvironmentService(
            repo,
            registry,
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());

    when(registry.find(EnvironmentId.of(ENV_ID)))
        .thenReturn(
            Optional.of(connectionAt(LiveEnvironmentStatus.READY, NOW, NOW.plusSeconds(300))));
    EnvironmentDTO ready = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));
    assertEquals(EnvironmentStatus.READY, ready.getStatus());
    assertEquals(NOW.plusSeconds(300), ready.getStatusExpiresAt());
    assertEquals(
        new EnvironmentSummaryStatus(EnvironmentStatus.READY, NOW.plusSeconds(300)),
        service.summaryStatus(EnvironmentId.of(ENV_ID)));

    when(registry.find(EnvironmentId.of(ENV_ID)))
        .thenReturn(
            Optional.of(connectionAt(LiveEnvironmentStatus.READY, NOW, NOW.plusSeconds(10))));
    EnvironmentDTO shortLease = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));
    assertEquals(NOW.plusSeconds(10), shortLease.getStatusExpiresAt());

    // 未过期的 CONNECTING 也必须给出截止时间：否则一个永远不 READY 的连接会让浏览器无限期保留旧状态。
    when(registry.find(EnvironmentId.of(ENV_ID)))
        .thenReturn(
            Optional.of(connectionAt(LiveEnvironmentStatus.CONNECTING, NOW, NOW.plusSeconds(30))));
    EnvironmentDTO connecting = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));
    assertEquals(EnvironmentStatus.CONNECTING, connecting.getStatus());
    assertEquals(NOW.plusSeconds(30), connecting.getStatusExpiresAt());
    assertEquals(
        new EnvironmentSummaryStatus(EnvironmentStatus.CONNECTING, NOW.plusSeconds(30)),
        service.summaryStatus(EnvironmentId.of(ENV_ID)));
  }

  /** 测试意图：状态只看 leaseUntil；心跳超时调小后 lastSeenAt 早于新窗口但租约未过期的 READY 连接仍为 READY。 */
  @Test
  void summaryStatusUsesLeaseUntilWhenLastSeenIsOlderThanCurrentHeartbeatTimeout() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentRegistry registry = mock(EnvironmentRegistry.class);
    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(environment("token", 0L));
    Instant leaseUntil = NOW.plusSeconds(300);
    when(registry.find(EnvironmentId.of(ENV_ID)))
        .thenReturn(
            Optional.of(
                connectionAt(LiveEnvironmentStatus.READY, NOW.minusSeconds(120), leaseUntil)));

    EnvironmentService service =
        new EnvironmentService(
            repo,
            registry,
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());

    assertEquals(
        new EnvironmentSummaryStatus(EnvironmentStatus.READY, leaseUntil),
        service.summaryStatus(EnvironmentId.of(ENV_ID)));
    EnvironmentDTO card = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));
    assertEquals(EnvironmentStatus.READY, card.getStatus());
    assertEquals(leaseUntil, card.getStatusExpiresAt());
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
  private static Environment environment(String registrationToken, long version) {
    Environment env = new Environment();
    env.setId(ENV_ID);
    env.setName("local-env");
    env.setRegistrationTokenHash(h(registrationToken));
    env.setConfigJson(DaemonConfigCodec.write(daemonConfig()));
    env.setVersion(version);
    env.setCreatedAt(NOW);
    env.setUpdatedAt(NOW);
    return env;
  }

  @Test
  void ownerCardRedactsSecretsAndRedactedViewCannotBeWrittenBack() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    Environment env = new Environment();
    env.setId(ENV_ID);
    env.setName("secret-env");
    String fullJson =
        "{\"bashExecutable\":null,\"proxyUrl\":null,\"mcpServers\":{"
            + "\"search\":{\"enabled\":true,\"description\":null,\"timeoutSeconds\":null,"
            + "\"cwd\":null,\"includeTools\":[],\"excludeTools\":[],\"type\":\"stdio\","
            + "\"command\":\"mcp\",\"args\":null,\"url\":null,"
            + "\"env\":{\"TOKEN\":\"private-env\"},\"headers\":null},"
            + "\"api\":{\"type\":\"http\",\"url\":\"https://mcp.example/api\","
            + "\"headers\":{\"Authorization\":\"private-header\"}}},"
            + "\"builtinAgentsMdPaths\":[\"~/.agents/AGENTS.md\"],\"localAgent\":null}";
    env.setConfigJson(fullJson);
    env.setVersion(2L);
    when(repo.findOwned(OWNER_ID, ENV_ID, true)).thenReturn(env);
    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(env);
    when(repo.updateById(any(), eq(2L))).thenReturn(true);
    EnvironmentService service =
        new EnvironmentService(
            repo,
            mock(EnvironmentRegistry.class),
            CLOCK,
            mock(StudioNoiseKeys.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());

    EnvironmentDTO card = service.get(OWNER_ID, EnvironmentId.of(ENV_ID));
    var viewServer = card.getDaemonConfig().getMcpServers().get("search");
    assertNull(viewServer.getEnv());
    assertEquals(Map.of("env.TOKEN", true), viewServer.getSecretConfigured());
    var api = card.getDaemonConfig().getMcpServers().get("api");
    assertNull(api.getHeaders());
    assertEquals(Map.of("headers.Authorization", true), api.getSecretConfigured());
    String publicJson = StrictJson.standard().write(card.getDaemonConfig(), "owner config");
    assertFalse(publicJson.contains("private-env"));
    assertFalse(publicJson.contains("private-header"));
    assertEquals(fullJson, env.getConfigJson());

    // Client echoes the redacted daemonConfig back with no secret patch: secrets must stay intact.
    EnvironmentUpdateDTO update = new EnvironmentUpdateDTO();
    update.setExpectedVersion(2L);
    update.setDaemonConfig(card.getDaemonConfig());
    service.update(OWNER_ID, EnvironmentId.of(ENV_ID), update);

    ArgumentCaptor<Environment> saved = ArgumentCaptor.forClass(Environment.class);
    verify(repo).updateById(saved.capture(), eq(2L));
    String writtenJson = saved.getValue().getConfigJson();
    assertEquals(
        "private-env",
        DaemonConfigCodec.read(writtenJson).getMcpServers().get("search").getEnv().get("TOKEN"));
    assertEquals(
        "private-header",
        DaemonConfigCodec.read(writtenJson)
            .getMcpServers()
            .get("api")
            .getHeaders()
            .get("Authorization"));
    assertFalse(writtenJson.contains("secretConfigured"));
  }

  private static EnvironmentConnection connection(List<EnvironmentEvent> events) {
    return new EnvironmentConnection(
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
