package fun.fengwk.kkstudio.platform.catalog.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.model.ModelTestData;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Owner-scoped Provider uniqueness, immutable identity fields, CAS behavior and credential
 * redaction.
 */
public class ProviderServiceTest extends PostgresSpringTestSupport {

  private static final UUID OWNER = UUID.randomUUID();

  @Autowired private ProviderService providerService;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ProviderRepository providerRepository;
  @Autowired private ModelService modelService;

  @BeforeEach
  void insertOwnerFixture() {
    jdbc.update(
        "insert into studio_user (id, username, password_hash, role) values (?, ?, ?, 'USER')",
        OWNER,
        "provider-service-" + OWNER.toString().substring(0, 8),
        "unused");
  }

  @Test
  public void shouldEnforceOwnerScopedNameAndRedactCredential() {
    String name = "provider-" + System.nanoTime();
    ProviderDTO provider = providerService.createProvider(OWNER, provider(name, "secret"));

    assertTrue(provider.getCredential().configured());
    assertNotNull(provider.getId());
    assertEquals(name, provider.getName());
    assertEquals(ProviderType.OPENAI, provider.getProviderType());
    assertEquals(0L, provider.getVersion());
    assertThrows(
        DomainException.class,
        () -> providerService.createProvider(OWNER, provider(name, "another")));
    assertTrue(
        providerService.listProviders(OWNER).stream()
            .anyMatch(candidate -> candidate.getName().equals(name)));

    ProviderUpdateDTO update =
        update(
            new SecretUpdate(SecretUpdate.Operation.SET, "rotated-secret"), provider.getVersion());
    ProviderDTO updated = providerService.updateProvider(OWNER, name, update);
    assertEquals(name, updated.getName());
    assertEquals(ProviderType.OPENAI, updated.getProviderType());
    assertTrue(updated.getCredential().configured());
    assertEquals(1L, updated.getVersion());
    assertThrows(DomainException.class, () -> providerService.updateProvider(OWNER, name, update));

    ProviderUpdateDTO badUpdate = new ProviderUpdateDTO();
    assertThrows(
        DomainException.class, () -> providerService.updateProvider(OWNER, name, badUpdate));
    assertThrows(
        DomainException.class,
        () -> providerService.updateProvider(OWNER, "missing-" + name, update));

    // 硬删除：行物理消失且同名立即可重建。
    providerService.deleteProvider(OWNER, name, updated.getVersion());
    assertEquals(
        0,
        jdbc.queryForObject("select count(*) from provider where name = ?", Integer.class, name));
    ProviderDTO recreated = providerService.createProvider(OWNER, provider(name, "replacement"));
    assertEquals(name, recreated.getName());
    providerService.deleteProvider(OWNER, name, recreated.getVersion());
    assertThrows(DomainException.class, () -> providerService.deleteProvider(OWNER, name, 0L));
  }

  /** 未配置超时落空列并按默认值返回；重试覆盖的 null、空数组与有值在持久层保持区别。 */
  @Test
  public void shouldStoreUnsetDefaultsAndRetryOverrideDistinctly() {
    String name = "provider-config-" + System.nanoTime();
    ProviderDTO created = providerService.createProvider(OWNER, provider(name, null));
    assertEquals(Long.valueOf(1_800_000L), created.getModelCallTimeoutMillis());
    assertEquals(Long.valueOf(120_000L), created.getModelCallIdleTimeoutMillis());
    assertNull(created.getModelHttpRetryStatusCodes());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from provider where name = ? and model_call_timeout_millis is null"
                + " and model_call_idle_timeout_millis is null and http_retry_status_codes is null",
            Integer.class,
            name));

    ProviderUpdateDTO disabled = update(SecretUpdate.keep(), created.getVersion());
    disabled.setModelHttpRetryStatusCodes(List.of());
    ProviderDTO disabledDto = providerService.updateProvider(OWNER, name, disabled);
    assertEquals(List.of(), disabledDto.getModelHttpRetryStatusCodes());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from provider where name = ? and http_retry_status_codes is not null"
                + " and cardinality(http_retry_status_codes) = 0",
            Integer.class,
            name));

    ProviderUpdateDTO configured = update(SecretUpdate.keep(), disabledDto.getVersion());
    configured.setModelCallTimeoutMillis(120_000L);
    configured.setModelCallIdleTimeoutMillis(3_000L);
    configured.setModelHttpRetryStatusCodes(List.of(408, 429));
    ProviderDTO configuredDto = providerService.updateProvider(OWNER, name, configured);
    assertEquals(Long.valueOf(120_000L), configuredDto.getModelCallTimeoutMillis());
    assertEquals(Long.valueOf(3_000L), configuredDto.getModelCallIdleTimeoutMillis());
    assertEquals(List.of(408, 429), configuredDto.getModelHttpRetryStatusCodes());

    ProviderUpdateDTO unset = update(SecretUpdate.keep(), configuredDto.getVersion());
    unset.setModelCallTimeoutMillis(null);
    unset.setModelCallIdleTimeoutMillis(null);
    unset.setModelHttpRetryStatusCodes(null);
    ProviderDTO unsetDto = providerService.updateProvider(OWNER, name, unset);
    assertEquals(Long.valueOf(1_800_000L), unsetDto.getModelCallTimeoutMillis());
    assertEquals(Long.valueOf(120_000L), unsetDto.getModelCallIdleTimeoutMillis());
    assertNull(unsetDto.getModelHttpRetryStatusCodes());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from provider where name = ? and model_call_timeout_millis is null"
                + " and model_call_idle_timeout_millis is null and http_retry_status_codes is null",
            Integer.class,
            name));
    providerService.deleteProvider(OWNER, name, unsetDto.getVersion());
  }

  /** 普通 PUT 不能让一个仍保留的模型配置失效。 */
  @Test
  void rejectsEndpointChangeThatInvalidatesStoredModel() {
    String name = "provider-cache-" + System.nanoTime();
    String original = "https://api.openai.com/v1";
    String proxy = "https://proxy.example/v1";
    ProviderCreateDTO spec = provider(name, "original-test-value");
    spec.setProviderType(ProviderType.OPENAI_RESPONSES);
    spec.setBaseUrl(original);
    ProviderDTO created = providerService.createProvider(OWNER, spec);
    SingleModelCreateDTO model = new SingleModelCreateDTO();
    model.setName(name + "-model");
    model.setProviderName(name);
    model.setModelId("gpt-5.5");
    ModelTestData.executable(model);
    model.getConfig().getVariants().getFirst().setPromptCacheRetention(PromptCacheRetention.LONG);
    var storedModel = modelService.createModel(OWNER, model);
    assertThrows(
        DomainException.class,
        () -> providerService.deleteProvider(OWNER, name, created.getVersion()));

    ProviderUpdateDTO change = update(SecretUpdate.clear(), created.getVersion());
    change.setBaseUrl(proxy);
    DomainException error =
        assertThrows(
            DomainException.class, () -> providerService.updateProvider(OWNER, name, change));
    assertTrue(error.getMessage().contains("LONG"));
    assertFalse(error.getMessage().contains(proxy));
    Provider unchanged = providerRepository.getByName(OWNER, name);
    assertEquals(original, unchanged.baseUrl());
    assertEquals(created.getVersion(), unchanged.version());
    assertTrue("original-test-value".equals(unchanged.credential()));

    change.setBaseUrl(" " + original + " ");
    change.setCredential(SecretUpdate.keep());
    ProviderDTO updated = providerService.updateProvider(OWNER, name, change);
    assertEquals(original, updated.getBaseUrl());
    modelService.deleteModel(OWNER, model.getName(), storedModel.getVersion());
    providerService.deleteProvider(OWNER, name, updated.getVersion());
  }

  /** 更新用 SecretUpdate 三态：KEEP 保留、CLEAR 清除、SET 覆盖。 */
  @Test
  public void shouldApplyCredentialSecretUpdates() {
    String name = "provider-secret-" + System.nanoTime();
    ProviderDTO created = providerService.createProvider(OWNER, provider(name, "initial"));
    assertTrue(created.getCredential().configured());

    ProviderDTO kept =
        providerService.updateProvider(
            OWNER, name, update(SecretUpdate.keep(), created.getVersion()));
    assertTrue(kept.getCredential().configured());

    ProviderDTO cleared =
        providerService.updateProvider(
            OWNER, name, update(SecretUpdate.clear(), kept.getVersion()));
    assertFalse(cleared.getCredential().configured());

    ProviderDTO set =
        providerService.updateProvider(
            OWNER,
            name,
            update(new SecretUpdate(SecretUpdate.Operation.SET, "next"), cleared.getVersion()));
    assertTrue(set.getCredential().configured());

    providerService.deleteProvider(OWNER, name, set.getVersion());
  }

  @Test
  public void concurrentUpdatesAllowExactlyOneWinningCas() throws Exception {
    String name = "provider-concurrent-" + System.nanoTime();
    ProviderDTO created = providerService.createProvider(OWNER, provider(name, "secret"));
    ProviderUpdateDTO first =
        update(new SecretUpdate(SecretUpdate.Operation.SET, "first-secret"), created.getVersion());
    ProviderUpdateDTO second =
        update(new SecretUpdate(SecretUpdate.Operation.SET, "second-secret"), created.getVersion());
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<ProviderDTO> firstResult =
          executor.submit(() -> updateAfter(start, ready, name, first));
      Future<ProviderDTO> secondResult =
          executor.submit(() -> updateAfter(start, ready, name, second));
      assertTrue(ready.await(5, TimeUnit.SECONDS));
      start.countDown();

      int successes = 0;
      Long currentVersion = null;
      for (Future<ProviderDTO> result : Arrays.asList(firstResult, secondResult)) {
        try {
          ProviderDTO updated = result.get(5, TimeUnit.SECONDS);
          successes++;
          currentVersion = updated.getVersion();
        } catch (ExecutionException error) {
          assertTrue(
              error.getCause() instanceof DomainException conflict
                  && conflict.code() == DomainErrorCode.VERSION_CONFLICT);
        }
      }
      assertEquals(1, successes);
      providerService.deleteProvider(OWNER, name, currentVersion);
    } finally {
      executor.shutdownNow();
    }
  }

  private ProviderDTO updateAfter(
      CountDownLatch start, CountDownLatch ready, String name, ProviderUpdateDTO update)
      throws InterruptedException {
    ready.countDown();
    start.await();
    return providerService.updateProvider(OWNER, name, update);
  }

  private static ProviderUpdateDTO update(SecretUpdate credential, long expectedVersion) {
    ProviderUpdateDTO update = new ProviderUpdateDTO();
    update.setCredential(credential);
    update.setModelCallTimeoutMillis(1_800_000L);
    update.setModelCallIdleTimeoutMillis(120_000L);
    update.setExpectedVersion(expectedVersion);
    return update;
  }

  private static ProviderCreateDTO provider(String name, String credential) {
    ProviderCreateDTO dto = new ProviderCreateDTO();
    dto.setName(name);
    dto.setProviderType(ProviderType.OPENAI);
    dto.setBaseUrl("https://example.invalid/v1");
    dto.setCredential(
        credential == null ? null : new SecretUpdate(SecretUpdate.Operation.SET, credential));
    return dto;
  }

  private boolean hasProperty(ProviderDTO provider, String property) {
    return Arrays.stream(provider.getClass().getDeclaredFields())
        .anyMatch(field -> field.getName().equals(property));
  }
}
