package fun.fengwk.kkstudio.platform.catalog.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderModelDiscovery;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.support.AgentEditableSupport;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Provider 服务的输入规范化、凭据补丁与 CAS 失败映射（仓库为替身，不触库）。 */
public class ProviderServiceUnitTest {

  private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-000000000001");

  private final ProviderRepository repository = mock(ProviderRepository.class);
  private final ProviderModelDiscovery discovery = mock(ProviderModelDiscovery.class);
  private final ModelRepository modelRepository = mock(ModelRepository.class);
  private final ProviderService service = newService();

  @BeforeEach
  void stubIdRead() {
    lenient()
        .when(repository.getById(eq(OWNER), any()))
        .thenAnswer(ignored -> existing(null, "{}"));
  }

  private ProviderService newService() {
    ObjectMapper objectMapper = JsonMapper.builder().build();
    return new ProviderService(
        repository,
        new ProviderConfigurationCodec(objectMapper),
        new AgentEditableSupport(),
        discovery,
        modelRepository,
        new ModelRuntimeConfigParser(objectMapper));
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

  // 测试意图: 断言 name/baseUrl/credential 仍受 schema 列宽约束，而 description 已放开为 text
  @Test
  public void shouldEnforceProviderSchemaStringLimitsAfterNormalization() {
    assertThrows(
        DomainException.class,
        () -> service.createProvider(OWNER, provider(" provider ", "c".repeat(512))));

    ProviderCreateDTO accepted = provider("n".repeat(64), "c".repeat(512));
    accepted.setDescription("d".repeat(4096));
    accepted.setBaseUrl("u".repeat(512));
    assertEquals("n".repeat(64), created(accepted).name());
    assertEquals("d".repeat(4096), created(accepted).description());

    assertThrows(
        DomainException.class, () -> service.createProvider(OWNER, provider("n".repeat(65), null)));
    assertThrows(
        DomainException.class,
        () -> service.createProvider(OWNER, provider("provider/name", null)));
    assertThrows(
        DomainException.class,
        () -> service.createProvider(OWNER, provider("provider", "c".repeat(513))));
    ProviderCreateDTO oversizedBaseUrl = provider("provider", "c".repeat(512));
    oversizedBaseUrl.setBaseUrl("u".repeat(513));
    assertThrows(DomainException.class, () -> service.createProvider(OWNER, oversizedBaseUrl));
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
    Provider kept = updated(existing("initial-secret", "{}"), update(SecretUpdate.keep()));
    assertEquals("initial-secret", kept.credential());
    assertEquals(
        "{\"modelCallTimeoutMillis\":1800000,\"modelCallIdleTimeoutMillis\":120000}",
        kept.configJson());

    Provider cleared = updated(existing("initial-secret", "{}"), update(SecretUpdate.clear()));
    assertNull(cleared.credential());

    Provider set = updated(existing(null, "{}"), update(SecretUpdate.set("next-secret")));
    assertEquals("next-secret", set.credential());
  }

  @Test
  public void shouldPersistRequiredTimeoutsAsWholeReplacement() {
    ProviderUpdateDTO update = update(SecretUpdate.keep());
    update.setModelCallTimeoutMillis(Duration.ofMinutes(2).toMillis());
    update.setModelCallIdleTimeoutMillis(Duration.ofSeconds(3).toMillis());
    Provider first = updated(existing(null, "{}"), update);

    ProviderUpdateDTO next = update(SecretUpdate.keep());
    next.setModelCallTimeoutMillis(Duration.ofMinutes(3).toMillis());
    next.setModelCallIdleTimeoutMillis(Duration.ofSeconds(5).toMillis());
    Provider second = updated(first, next);

    assertEquals(
        "{\"modelCallTimeoutMillis\":180000,\"modelCallIdleTimeoutMillis\":5000}",
        second.configJson());
  }

  @Test
  public void shouldNotRetainMalformedExistingConfigurationCause() {
    // 测试意图：更新路径读取损坏的持久配置时，不把可能携带原始配置的解析器 cause 暴露给
    // Web 异常边界。
    Provider provider = existing("initial-secret", "{\"credential\":\"sensitive-value\"");
    when(repository.getByNameForUpdate(OWNER, "provider")).thenReturn(provider);

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> service.updateProvider(OWNER, "provider", update(SecretUpdate.keep())));

    assertFalse(error.getMessage().contains("sensitive-value"));
    assertNull(error.getCause());
  }

  @Test
  public void updateRejectsMissingOrStaleExpectedVersionBeforeMutating() {
    assertThrows(
        DomainException.class,
        () -> service.updateProvider(OWNER, "provider", new ProviderUpdateDTO()));

    when(repository.getByNameForUpdate(OWNER, "provider")).thenReturn(existing(null, "{}", 1L));
    assertThrows(
        DomainException.class,
        () ->
            service.updateProvider(OWNER, "provider", versioned(update(SecretUpdate.keep()), 0L)));
    verify(repository, never()).updateById(any(), anyLong());
  }

  @Test
  public void updateCasFailureDistinguishesMissingRowFromNewerVersion() {
    when(repository.getByNameForUpdate(OWNER, "provider")).thenReturn(existing(null, "{}"));
    when(repository.updateById(any(), eq(0L))).thenReturn(false);
    ProviderUpdateDTO update = versioned(update(SecretUpdate.keep()), 0L);

    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(DomainException.class, () -> service.updateProvider(OWNER, "provider", update))
            .code());

    when(repository.getByName(OWNER, "provider")).thenReturn(existing(null, "{}", 5L));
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

  // ---- 导入 upsert ----

  /** 导入不存在的 Provider 走创建，复用普通 create 的唯一约束。 */
  @Test
  public void importCreatesWhenAbsent() {
    when(repository.create(any())).thenReturn(true);
    when(repository.getByName(OWNER, "provider")).thenReturn(existing(null, "{}"));

    ProviderDTO imported =
        service.importProvider(OWNER, properties(ProviderType.OPENAI, null), Set.of());

    assertEquals("provider", imported.getName());
    verify(repository).create(any());
    verify(repository, never()).updateById(any(), anyLong());
  }

  /** 导入已有 Provider 用读取到的当前版本做 CAS；null/空白凭据按文件事实清空，与普通更新的保留语义相反。 */
  @Test
  public void importUpdatesExistingWithReadVersionAndClearsMissingCredential() {
    Provider current = existing("initial-secret", "{}", null, 3L);
    when(repository.getByNameForUpdate(OWNER, "provider")).thenReturn(current);
    when(repository.getByName(OWNER, "provider")).thenReturn(current);
    when(repository.updateById(any(), eq(3L))).thenReturn(true);

    service.importProvider(OWNER, properties(ProviderType.OPENAI, "   "), Set.of());

    ArgumentCaptor<Provider> captor = ArgumentCaptor.forClass(Provider.class);
    verify(repository).updateById(captor.capture(), eq(3L));
    assertNull(captor.getValue().credential());
    verify(repository, never()).create(any());
  }

  /** 导入恢复原始凭据时写入该值。 */
  @Test
  public void importRestoresCredential() {
    Provider current = existing(null, "{}", "http://localhost:8080", 0L);
    when(repository.getByNameForUpdate(OWNER, "provider")).thenReturn(current);
    when(repository.getByName(OWNER, "provider")).thenReturn(current);
    when(repository.updateById(any(), eq(0L))).thenReturn(true);
    ProviderCreateDTO props = properties(ProviderType.OPENAI, "restored-secret");
    props.setBaseUrl("http://localhost:8080");

    service.importProvider(OWNER, props, Set.of());

    ArgumentCaptor<Provider> captor = ArgumentCaptor.forClass(Provider.class);
    verify(repository).updateById(captor.capture(), eq(0L));
    assertEquals("restored-secret", captor.getValue().credential());
  }

  /** 导入 CAS 失败：行已消失为未找到，版本已前进为版本冲突。 */
  @Test
  public void importCasFailureMapsToNotFoundOrConflict() {
    ProviderCreateDTO properties = properties(ProviderType.OPENAI, null);
    when(repository.updateById(any(), eq(3L))).thenReturn(false);

    when(repository.getByNameForUpdate(OWNER, "provider")).thenReturn(existing(null, "{}", 3L));
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class, () -> service.importProvider(OWNER, properties, Set.of()))
            .code());

    when(repository.getByName(OWNER, "provider")).thenReturn(existing(null, "{}", 4L));
    assertEquals(
        DomainErrorCode.VERSION_CONFLICT,
        assertThrows(
                DomainException.class, () -> service.importProvider(OWNER, properties, Set.of()))
            .code());
  }

  /** 导入创建遇到唯一约束竞争时映射为重复业务错误。 */
  @Test
  public void importCreateDuplicateKeyThrowsDuplicate() {
    when(repository.create(any())).thenThrow(new DuplicateKeyException("dup"));

    assertThrows(
        DomainException.class,
        () -> service.importProvider(OWNER, properties(ProviderType.OPENAI, null), Set.of()));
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

  /** 同名不同类型：换协议即新建 Provider，导入必须拒绝，不能把既有模型接到另一协议上。 */
  @Test
  public void importRejectsTypeChangeOfExistingProvider() {
    when(repository.getByNameForUpdate(OWNER, "provider"))
        .thenReturn(existing(ProviderType.ANTHROPIC, null, "{}"));

    DomainException error =
        assertThrows(
            DomainException.class,
            () -> service.importProvider(OWNER, properties(ProviderType.OPENAI, null), Set.of()));

    assertEquals(DomainErrorCode.CONFLICT, error.code());
    assertEquals("PROVIDER_TYPE_IMMUTABLE", error.reason());
    verify(repository, never()).updateById(any(), anyLong());
  }

  // ---- 删除 ----

  @Test
  public void deleteChecksVersionBeforeReferencesAndMapsCasFailure() {
    assertThrows(DomainException.class, () -> service.deleteProvider(OWNER, "provider", 0L));

    Provider provider = existing(null, "{}", 1L);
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
    when(repository.getByName(OWNER, "provider")).thenReturn(existing(null, "{}", 5L));
    assertThrows(DomainException.class, () -> service.deleteProvider(OWNER, "provider", 1L));
  }

  // ---- 远端模型发现 ----

  /** 远端模型发现使用已保存的连接配置；地址错误与上游失败分别映射为校验与上游错误。 */
  @Test
  public void shouldListRemoteModelsWithSavedConnection() {
    Provider provider = existing("k", "{}", "https://h/v1");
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

  // ---- 辅助 ----

  /** 创建并返回传给仓库的实体。 */
  private Provider created(ProviderCreateDTO dto) {
    when(repository.create(any())).thenReturn(true);
    when(repository.getById(eq(OWNER), any())).thenReturn(existing(null, "{}"));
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
        credential == null || credential.isBlank() ? null : SecretUpdate.set(credential));
    return properties;
  }

  private static Provider existing(String credential, String configJson) {
    return existing(ProviderType.OPENAI, credential, configJson);
  }

  private static Provider existing(
      ProviderType providerType, String credential, String configJson) {
    return new Provider(
        UUID.randomUUID(),
        OWNER,
        "provider",
        null,
        providerType,
        null,
        credential,
        configJson,
        0L,
        null,
        null);
  }

  private static Provider existing(String credential, String configJson, long version) {
    return existing(credential, configJson, null, version);
  }

  private static Provider existing(String credential, String configJson, String baseUrl) {
    return existing(credential, configJson, baseUrl, 0L);
  }

  private static Provider existing(
      String credential, String configJson, String baseUrl, long version) {
    return new Provider(
        UUID.randomUUID(),
        OWNER,
        "provider",
        null,
        ProviderType.OPENAI,
        baseUrl,
        credential,
        configJson,
        version,
        null,
        null);
  }
}
