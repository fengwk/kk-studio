package fun.fengwk.kkstudio.platform.environment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.environment.config.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateDTO;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.RegistrationTokens;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

/** 卡片完整配置写入必须走同一 CAS，且 name 不参与更新请求。 */
class EnvironmentUpdateServiceTest {

  private static final Long ENV_ID = TestIds.id(135);
  private static final Long OWNER_ID = TestIds.id(136);
  private static final Instant NOW = Instant.parse("2026-07-26T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

  @Test
  void updateReplacesNoteAndCompleteConfigThroughCas() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    Environment env = environment(3L);
    when(repo.findOwned(OWNER_ID, ENV_ID, true)).thenReturn(env);
    when(repo.updateById(env, 3L)).thenReturn(true);
    Environment updated = environment(4L);
    updated.setNote("新备注");
    updated.setRelayOnly(true);
    DaemonConfigDTO config = daemonConfig();
    config.setProxyUrl("http://127.0.0.1:7890");
    updated.setConfigJson(DaemonConfigCodec.write(config));
    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(updated);

    EnvironmentService service = service(repo);
    EnvironmentUpdateDTO request = new EnvironmentUpdateDTO();
    request.setExpectedVersion(3L);
    request.setNote("  新备注  ");
    request.setRelayOnly(true);
    request.setDaemonConfig(config);

    EnvironmentDTO card = service.update(OWNER_ID, EnvironmentId.of(ENV_ID), request);

    assertEquals("新备注", card.getNote());
    assertEquals(true, card.isRelayOnly());
    assertEquals("http://127.0.0.1:7890", card.getDaemonConfig().getProxyUrl());
    assertEquals(4L, card.getVersion());
    ArgumentCaptor<Environment> written = ArgumentCaptor.forClass(Environment.class);
    verify(repo).updateById(written.capture(), eq(3L));
    assertEquals("新备注", written.getValue().getNote());
    assertEquals(true, written.getValue().isRelayOnly());
    assertEquals(
        "http://127.0.0.1:7890",
        DaemonConfigCodec.read(written.getValue().getConfigJson()).getProxyUrl());
  }

  @Test
  void updateWritesEvenWhenTheRequestedContentIsUnchanged() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    Environment env = environment(7L);
    when(repo.findOwned(OWNER_ID, ENV_ID, true)).thenReturn(env);
    when(repo.updateById(env, 7L)).thenReturn(true);
    when(repo.findOwned(OWNER_ID, ENV_ID, false)).thenReturn(environment(8L));

    EnvironmentService service = service(repo);
    EnvironmentUpdateDTO request = new EnvironmentUpdateDTO();
    request.setExpectedVersion(7L);
    request.setNote(env.getNote());
    request.setDaemonConfig(DaemonConfigCodec.read(env.getConfigJson()));

    service.update(OWNER_ID, EnvironmentId.of(ENV_ID), request);

    verify(repo).updateById(env, 7L);
  }

  @Test
  void updateRejectsMissingVersionAndInvalidConfigBeforeWriting() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentService service = service(repo);

    assertThrows(
        DomainException.class, () -> service.update(OWNER_ID, EnvironmentId.of(ENV_ID), null));

    EnvironmentUpdateDTO missingVersion = new EnvironmentUpdateDTO();
    missingVersion.setDaemonConfig(daemonConfig());
    assertThrows(
        DomainException.class,
        () -> service.update(OWNER_ID, EnvironmentId.of(ENV_ID), missingVersion));

    EnvironmentUpdateDTO missingConfig = new EnvironmentUpdateDTO();
    missingConfig.setExpectedVersion(0L);
    when(repo.findOwned(OWNER_ID, ENV_ID, true)).thenReturn(environment(0L));
    DomainException invalid =
        assertThrows(
            DomainException.class,
            () -> service.update(OWNER_ID, EnvironmentId.of(ENV_ID), missingConfig));
    assertEquals(DomainErrorCode.VALIDATION, invalid.code());
    assertEquals("daemonConfig: must be an object", invalid.getMessage());
    verify(repo, never()).updateById(any(), anyLong());
  }

  @Test
  void updateRejectsStaleVersionBeforeWriting() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    EnvironmentService service = service(repo);

    EnvironmentUpdateDTO stale = new EnvironmentUpdateDTO();
    stale.setExpectedVersion(0L);
    stale.setDaemonConfig(daemonConfig());
    when(repo.findOwned(OWNER_ID, ENV_ID, true)).thenReturn(environment(2L));
    DomainException conflict =
        assertThrows(
            DomainException.class, () -> service.update(OWNER_ID, EnvironmentId.of(ENV_ID), stale));
    assertEquals(DomainErrorCode.VERSION_CONFLICT, conflict.code());
    verify(repo, never()).updateById(any(), anyLong());
  }

  @Test
  void createRequiresCompleteConfigAndNormalizesBlankNote() {
    EnvironmentRepository repo = mock(EnvironmentRepository.class);
    when(repo.create(any())).thenReturn(true);
    when(repo.findOwned(eq(OWNER_ID), any(), eq(false)))
        .thenAnswer(
            invocation -> {
              Environment created = environment(0L);
              created.setId(invocation.getArgument(1));
              created.setName("card");
              created.setNote(null);
              return created;
            });
    EnvironmentService service = service(repo);

    EnvironmentCreateDTO create = new EnvironmentCreateDTO();
    create.setName("card");
    create.setNote("   ");
    assertThrows(DomainException.class, () -> service.create(OWNER_ID, create));

    create.setDaemonConfig(daemonConfig());
    EnvironmentDTO card = service.create(OWNER_ID, create);

    assertNull(card.getNote());
    assertEquals("http://127.0.0.1:7890", card.getDaemonConfig().getProxyUrl());
  }

  private static EnvironmentService service(EnvironmentRepository repo) {
    return new EnvironmentService(
        repo,
        mock(EnvironmentRegistry.class),
        CLOCK,
        mock(StudioNoiseKeys.class),
        mock(ApplicationEventPublisher.class),
        mock(EnvironmentShareService.class),
        TestIds.generator());
  }

  private static Environment environment(long version) {
    Environment env = new Environment();
    env.setId(ENV_ID);
    env.setOwnerUserId(OWNER_ID);
    env.setName("local-env");
    env.setNote("旧备注");
    env.setRegistrationTokenHash(RegistrationTokens.hash("token"));
    env.setConfigJson(DaemonConfigCodec.write(daemonConfig()));
    env.setVersion(version);
    env.setCreatedAt(NOW);
    env.setUpdatedAt(NOW);
    return env;
  }

  private static DaemonConfigDTO daemonConfig() {
    DaemonConfigDTO config = new DaemonConfigDTO();
    config.setProxyUrl("http://127.0.0.1:7890");
    return config;
  }
}
