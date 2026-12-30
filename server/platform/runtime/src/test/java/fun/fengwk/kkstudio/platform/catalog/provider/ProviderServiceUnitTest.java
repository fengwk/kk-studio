package fun.fengwk.kkstudio.platform.catalog.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderModelDiscovery;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpRequestSender;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.catalog.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.support.AgentEditableSupport;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Provider 服务的输入规范化、凭据补丁与 CAS 失败映射（仓库为替身，不触库）。 */
public class ProviderServiceUnitTest {

  private static final Long OWNER = TestIds.id(1);

  private final ProviderRepository repository = mock(ProviderRepository.class);
  private final ProviderModelDiscovery discovery = mock(ProviderModelDiscovery.class);
  private final ModelRepository modelRepository = mock(ModelRepository.class);
  private final ProviderService service = newService();

  @BeforeEach
  void stubIdRead() {
    lenient().when(repository.getById(eq(OWNER), any())).thenAnswer(ignored -> existing(null));
  }

  private ProviderService newService() {
    return new ProviderService(
        repository,
        new AgentEditableSupport(),
        discovery,
        modelRepository,
        new ModelRuntimeConfigParser(JsonMapper.builder().build()),
        TestIds.generator());
  }

  // ---- 创建与规范化 ----

  @Test
  public void shouldRejectInvalidProviderConfiguration() {
    assertThrows(DomainException.class, () -> service.createProvider(OWNER, null));
    assertThrows(DomainException.class, () -> service.createProvider(OWNER, provider(" ", null)));

    // 协议类型是枚举，未知 wire 值在 HTTP 边界即被拒绝；服务仍防御性拒绝缺失类型。
    ProviderCreateDTO missingType = provider("provider", null);
    missingType.setProviderType(null);
    assertThrows(DomainException.class, () -> service.createProvider(OWNER, missingType));

    ProviderCreateDTO invalidTimeout = provider("provider", null);
    invalidTimeout.setModelCallIdleTimeoutMillis(0L);
    assertThrows(DomainException.class, () -> service.createProvider(OWNER, invalidTimeout));
    verify(repository, never()).create(any());
  }

  @Test
  public void rejectsInvalidBaseUrlOnCreateAndUpdateAndAllowsBlank() {
    Provider current = existing(null, "https://api.example.com/v1", 0L);
    when(repository.getByNameForUpdate(OWNER, "provider")).thenReturn(current);

    for (String invalid : List.of("api.openai.com/v1", "not a url", "https://user:pw@host/v1")) {
      ProviderCreateDTO create = provider("provider", null);
      create.setBaseUrl(invalid);
      DomainException createError =
          assertThrows(DomainException.class, () -> service.createProvider(OWNER, create), invalid);
      assertEquals(DomainErrorCode.VALIDATION, createError.code());
      assertEquals(false, createError.getMessage().contains(invalid));

      ProviderUpdateDTO update = versioned(update(SecretUpdate.keep()), 0L);
      update.setBaseUrl(invalid);
      DomainException updateError =
          assertThrows(
              DomainException.class,
              () -> service.updateProvider(OWNER, "provider", update),
              invalid);
      assertEquals(DomainErrorCode.VALIDATION, updateError.code());
      assertEquals(false, updateError.getMessage().contains(invalid));
    }
    verify(repository, never()).create(any());
    verify(repository, never()).updateById(any(), anyLong());

    ProviderCreateDTO emptyCreate = provider("empty-url-provider", null);
    emptyCreate.setBaseUrl("   ");
    assertNull(created(emptyCreate).baseUrl());

    ProviderUpdateDTO emptyUpdate = update(SecretUpdate.keep());
    emptyUpdate.setBaseUrl("");
    assertNull(updated(current, emptyUpdate).baseUrl());
  }

  // 测试意图: 断言 name/baseUrl/credential 仍受 schema 列宽约束，而 description 已放开为 text
  @Test
  public void shouldEnforceProviderSchemaStringLimitsAfterNormalization() {
    assertThrows(
        DomainException.class,
        () -> service.createProvider(OWNER, provider(" provider ", "c".repeat(512))));

    ProviderCreateDTO accepted = provider("n".repeat(64), "c".repeat(512));
    String maxBaseUrl = "https://example.com/" + "a".repeat(512 - "https://example.com/".length());
    accepted.setDescription("d".repeat(4096));
    accepted.setBaseUrl(maxBaseUrl);
    Provider stored = created(accepted);
    assertEquals("n".repeat(64), stored.name());
    assertEquals("d".repeat(4096), stored.description());
    assertEquals(maxBaseUrl, stored.baseUrl());

    assertThrows(
        DomainException.class, () -> service.createProvider(OWNER, provider("n".repeat(65), null)));
    assertThrows(
        DomainException.class,
        () -> service.createProvider(OWNER, provider("provider/name", null)));
    assertThrows(
        DomainException.class,
        () -> service.createProvider(OWNER, provider("provider", "c".repeat(513))));
    ProviderCreateDTO oversizedBaseUrl = provider("provider", "c".repeat(512));
    oversizedBaseUrl.setBaseUrl(maxBaseUrl + "a");
    assertThrows(DomainException.class, () -> service.createProvider(OWNER, oversizedBaseUrl));
  }

  @Test
  public void storesUnsetTimeoutsAsNullAndReadsProductDefaults() {
    Provider stored = created(provider("provider", null));

    assertNull(stored.modelCallTimeoutMillis());
    assertNull(stored.modelCallIdleTimeoutMillis());
    assertEquals(ModelCallTimeoutPolicy.DEFAULT, stored.timeoutPolicy());
    assertThrows(
        IllegalArgumentException.class,
        () -> existing(null).toBuilder().modelCallTimeoutMillis(0L).build());
  }

  @Test
  public void distinguishesInheritedRetryFromEmptyOverride() {
    Provider inherited = created(provider("provider", null));
    assertNull(inherited.httpRetryPolicy());
    assertNull(inherited.httpRetryStatusCodes());

    ProviderCreateDTO disabledSpec = provider("provider", null);
    disabledSpec.setModelHttpRetryStatusCodes(List.of());
    Provider disabled = created(disabledSpec);
    assertNotNull(disabled.httpRetryPolicy());
    assertEquals(List.of(), disabled.httpRetryStatusCodes());

    ProviderCreateDTO configuredSpec = provider("provider", null);
    configuredSpec.setModelHttpRetryStatusCodes(List.of(408, 429));
    assertEquals(List.of(408, 429), created(configuredSpec).httpRetryStatusCodes());
  }

  @Test
  public void updateReplacesRetryOverrideAndClearsWithNull() {
    ProviderUpdateDTO set = update(SecretUpdate.keep());
    set.setModelHttpRetryStatusCodes(List.of(500, 503));
    Provider configured = updated(existing("secret"), set);
    assertEquals(List.of(500, 503), configured.httpRetryStatusCodes());

    ProviderUpdateDTO clear = update(SecretUpdate.keep());
    clear.setModelHttpRetryStatusCodes(null);
    Provider cleared = updated(configured, clear);
    assertNull(cleared.httpRetryPolicy());
    assertNull(cleared.httpRetryStatusCodes());

    ProviderUpdateDTO disable = update(SecretUpdate.keep());
    disable.setModelHttpRetryStatusCodes(List.of());
    Provider disabled = updated(cleared, disable);
    assertNotNull(disabled.httpRetryPolicy());
    assertEquals(List.of(), disabled.httpRetryStatusCodes());
  }

  @Test
  public void rejectsInvalidTimeoutAndRetryStatusBoundaries() {
    ProviderCreateDTO zeroTimeout = provider("provider", null);
    zeroTimeout.setModelCallTimeoutMillis(0L);
    assertThrows(DomainException.class, () -> service.createProvider(OWNER, zeroTimeout));

    ProviderCreateDTO negativeIdle = provider("provider", null);
    negativeIdle.setModelCallIdleTimeoutMillis(-1L);
    assertThrows(DomainException.class, () -> service.createProvider(OWNER, negativeIdle));

    ProviderCreateDTO outOfRange = provider("provider", null);
    outOfRange.setModelHttpRetryStatusCodes(List.of(399));
    assertThrows(DomainException.class, () -> service.createProvider(OWNER, outOfRange));

    ProviderCreateDTO tooHigh = provider("provider", null);
    tooHigh.setModelHttpRetryStatusCodes(List.of(600));
    assertThrows(DomainException.class, () -> service.createProvider(OWNER, tooHigh));

    ProviderCreateDTO duplicate = provider("provider", null);
    duplicate.setModelHttpRetryStatusCodes(List.of(429, 429));
    assertThrows(DomainException.class, () -> service.createProvider(OWNER, duplicate));

    ProviderCreateDTO withNull = provider("provider", null);
    withNull.setModelHttpRetryStatusCodes(Arrays.asList(429, null));
    assertThrows(DomainException.class, () -> service.createProvider(OWNER, withNull));

    verify(repository, never()).create(any());
  }

  @Test
  public void createKeepsMissingCredentialAbsent() {
    Provider created = created(provider("new-provider", "   "));

    assertNull(created.credential());
    assertNull(created.version());
  }

  @Test
  public void createMapsRepositoryFailures() {
    ProviderCreateDTO create = provider("provider", null);
    when(repository.create(any())).thenReturn(false);
    assertThrows(IllegalStateException.class, () -> service.createProvider(OWNER, create));

    // 创建直接依赖主键唯一约束：数据库重复键映射为 DomainException。
    when(repository.create(any())).thenThrow(new DuplicateKeyException("dup"));
    assertThrows(DomainException.class, () -> service.createProvider(OWNER, create));
  }

  // ---- 更新与凭据补丁 ----

  @Test
  public void shouldRetainCredentialOnKeepAndClearItOnClear() {
    Provider kept = updated(existing("initial-secret"), update(SecretUpdate.keep()));
    assertEquals("initial-secret", kept.credential());
    assertEquals(1_800_000L, kept.modelCallTimeoutMillis());
    assertEquals(120_000L, kept.modelCallIdleTimeoutMillis());
    assertNull(kept.httpRetryPolicy());

    Provider cleared = updated(existing("initial-secret"), update(SecretUpdate.clear()));
    assertNull(cleared.credential());

    String credentialAtLimit = "𐐀".repeat(512);
    Provider set =
        updated(
            existing(null),
            update(new SecretUpdate(SecretUpdate.Operation.SET, credentialAtLimit)));
    assertEquals(credentialAtLimit, set.credential());
  }

  @Test
  public void shouldPersistRequiredTimeoutsAsWholeReplacement() {
    ProviderUpdateDTO update = update(SecretUpdate.keep());
    update.setModelCallTimeoutMillis(Duration.ofMinutes(2).toMillis());
    update.setModelCallIdleTimeoutMillis(Duration.ofSeconds(3).toMillis());
    Provider first = updated(existing(null), update);

    ProviderUpdateDTO next = update(SecretUpdate.keep());
    next.setModelCallTimeoutMillis(Duration.ofMinutes(3).toMillis());
    next.setModelCallIdleTimeoutMillis(Duration.ofSeconds(5).toMillis());
    Provider second = updated(first, next);

    assertEquals(180_000L, second.modelCallTimeoutMillis());
    assertEquals(5_000L, second.modelCallIdleTimeoutMillis());
  }

  @Test
  public void updateRejectsMissingOrStaleExpectedVersionBeforeMutating() {
    assertThrows(
        DomainException.class,
        () -> service.updateProvider(OWNER, "provider", new ProviderUpdateDTO()));

    when(repository.getByNameForUpdate(OWNER, "provider")).thenReturn(existing(null, null, 1L));
    assertThrows(
        DomainException.class,
        () ->
            service.updateProvider(OWNER, "provider", versioned(update(SecretUpdate.keep()), 0L)));
    verify(repository, never()).updateById(any(), anyLong());
  }

  @Test
  public void updateCasFailureDistinguishesMissingRowFromNewerVersion() {
    when(repository.getByNameForUpdate(OWNER, "provider")).thenReturn(existing(null));
    when(repository.updateById(any(), eq(0L))).thenReturn(false);
    ProviderUpdateDTO update = versioned(update(SecretUpdate.keep()), 0L);

    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(DomainException.class, () -> service.updateProvider(OWNER, "provider", update))
            .code());

    when(repository.getByName(OWNER, "provider")).thenReturn(existing(null, null, 5L));
    assertEquals(
        DomainErrorCode.VERSION_CONFLICT,
        assertThrows(DomainException.class, () -> service.updateProvider(OWNER, "provider", update))
            .code());
  }

  @Test
  public void updateOfMissingProviderIsNotFound() {
    assertThrows(
        DomainException.class,
        () -> service.updateProvider(OWNER, "missing", versioned(update(SecretUpdate.keep()), 0L)));
  }

  @Test
  public void validateImportAppliesCreationRulesWithoutPersisting() {
    service.validateImport(properties(ProviderType.OPENAI, null));
    assertThrows(
        DomainException.class,
        () -> service.validateImport(propertiesWithName(" ", ProviderType.OPENAI, null)));
    assertThrows(
        DomainException.class,
        () -> service.validateImport(propertiesWithName("provider", null, null)));
    verify(repository, never()).create(any());
  }

  // ---- 删除 ----

  @Test
  public void deleteChecksVersionBeforeReferencesAndMapsCasFailure() {
    assertThrows(DomainException.class, () -> service.deleteProvider(OWNER, "provider", 0L));

    Provider provider = existing(null, null, 1L);
    when(repository.getByNameForUpdate(OWNER, "provider")).thenReturn(provider);
    // 版本过期优先于引用检查。
    when(modelRepository.listByProvider(OWNER, provider.id()))
        .thenReturn(List.of(mock(Model.class)));
    assertThrows(DomainException.class, () -> service.deleteProvider(OWNER, "provider", 0L));
    verify(modelRepository, never()).listByProvider(OWNER, provider.id());

    assertThrows(DomainException.class, () -> service.deleteProvider(OWNER, "provider", 1L));
    verify(repository, never()).deleteById(any(), any(), anyLong());

    when(modelRepository.listByProvider(OWNER, provider.id())).thenReturn(List.of());
    when(repository.deleteById(OWNER, provider.id(), 1L)).thenReturn(false);
    when(repository.getByName(OWNER, "provider")).thenReturn(null);
    assertThrows(DomainException.class, () -> service.deleteProvider(OWNER, "provider", 1L));
    when(repository.getByName(OWNER, "provider")).thenReturn(existing(null, null, 5L));
    assertThrows(DomainException.class, () -> service.deleteProvider(OWNER, "provider", 1L));
  }

  // ---- 远端模型发现 ----

  /** 远端模型发现使用已保存的连接配置；地址错误与上游失败分别映射为校验与上游错误。 */
  @Test
  public void shouldListRemoteModelsWithSavedConnection() {
    Provider provider = existing("k", "https://h/v1");
    when(repository.getByName(OWNER, "provider")).thenReturn(provider);

    when(discovery.listModelIds(ProviderType.OPENAI, "https://h/v1", "k"))
        .thenReturn(List.of("m1"));
    assertEquals(List.of("m1"), service.listRemoteModelIds(OWNER, "provider"));

    when(discovery.listModelIds(ProviderType.OPENAI, "https://h/v1", "k"))
        .thenThrow(new IllegalArgumentException("bad url"));
    assertEquals(
        "bad url",
        assertThrows(DomainException.class, () -> service.listRemoteModelIds(OWNER, "provider"))
            .getMessage());

    doThrow(new ProviderModelDiscovery.Failure("HTTP 401"))
        .when(discovery)
        .listModelIds(ProviderType.OPENAI, "https://h/v1", "k");
    assertEquals(
        "HTTP 401",
        assertThrows(DomainException.class, () -> service.listRemoteModelIds(OWNER, "provider"))
            .getMessage());
  }

  @Test
  void invalidCredentialHeaderReportsOnlyFieldAndReason() {
    Provider provider = existing("synthetic-header-value\ninvalid", "https://provider.example/v1");
    when(repository.getByName(OWNER, "provider")).thenReturn(provider);
    HttpRequestSender sender = mock(HttpRequestSender.class);
    ProviderService serviceWithDiscovery =
        new ProviderService(
            repository,
            new AgentEditableSupport(),
            new ProviderModelDiscovery(sender, Duration.ofSeconds(1)),
            modelRepository,
            mock(ModelRuntimeConfigParser.class),
            TestIds.generator());

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> serviceWithDiscovery.listRemoteModelIds(OWNER, "provider"));
    assertEquals(DomainErrorCode.VALIDATION, error.code());
    assertEquals("invalid provider credential header value", error.getMessage());
    assertEquals(Map.of("credential", "invalid HTTP header value"), error.errors());
    assertNull(error.getCause());
    verifyNoInteractions(sender);
  }

  // ---- 辅助 ----

  /** 创建并返回传给仓库的实体。 */
  private Provider created(ProviderCreateDTO dto) {
    when(repository.create(any())).thenReturn(true);
    when(repository.getById(eq(OWNER), any())).thenReturn(existing(null));
    service.createProvider(OWNER, dto);
    ArgumentCaptor<Provider> captor = ArgumentCaptor.forClass(Provider.class);
    verify(repository, atLeastOnce()).create(captor.capture());
    return captor.getValue();
  }

  /** 以 expectedVersion 等于当前版本更新，并返回传给仓库的实体。 */
  private Provider updated(Provider current, ProviderUpdateDTO update) {
    when(repository.getByNameForUpdate(OWNER, "provider")).thenReturn(current);
    when(repository.getByName(OWNER, "provider")).thenReturn(current);
    when(repository.updateById(any(), anyLong())).thenReturn(true);
    versioned(update, current.version());
    service.updateProvider(OWNER, "provider", update);
    ArgumentCaptor<Provider> captor = ArgumentCaptor.forClass(Provider.class);
    verify(repository, atLeastOnce()).updateById(captor.capture(), anyLong());
    return captor.getValue();
  }

  private static ProviderUpdateDTO versioned(ProviderUpdateDTO update, long version) {
    update.setExpectedVersion(version);
    return update;
  }

  private static ProviderUpdateDTO update(SecretUpdate credential) {
    ProviderUpdateDTO update = new ProviderUpdateDTO();
    update.setCredential(credential);
    update.setModelCallTimeoutMillis(1_800_000L);
    update.setModelCallIdleTimeoutMillis(120_000L);
    return update;
  }

  private static ProviderCreateDTO provider(String name, String credential) {
    return propertiesWithName(name, ProviderType.OPENAI, credential);
  }

  private static ProviderCreateDTO properties(ProviderType providerType, String credential) {
    ProviderCreateDTO properties = propertiesWithName("provider", providerType, credential);
    return properties;
  }

  private static ProviderCreateDTO propertiesWithName(
      String name, ProviderType providerType, String credential) {
    ProviderCreateDTO properties = new ProviderCreateDTO();
    properties.setName(name);
    properties.setProviderType(providerType);
    properties.setCredential(
        credential == null || credential.isBlank()
            ? null
            : new SecretUpdate(SecretUpdate.Operation.SET, credential));
    return properties;
  }

  private static Provider existing(String credential) {
    return existing(credential, null, 0L);
  }

  private static Provider existing(String credential, String baseUrl) {
    return existing(credential, baseUrl, 0L);
  }

  private static Provider existing(String credential, String baseUrl, long version) {
    return new Provider(
        TestIds.next(),
        OWNER,
        "provider",
        null,
        ProviderType.OPENAI,
        baseUrl,
        credential,
        null,
        null,
        null,
        version,
        null,
        null);
  }
}
