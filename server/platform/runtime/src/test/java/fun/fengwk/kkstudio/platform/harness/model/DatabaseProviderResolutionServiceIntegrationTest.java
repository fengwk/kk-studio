package fun.fengwk.kkstudio.platform.harness.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.ModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.ModelProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 基于 PostgreSQL 的 attempt-time Provider 解析证据：保留 Provider type affinity，并在每次解析时使用当前连接配置。 */
class DatabaseProviderResolutionServiceIntegrationTest extends PostgresSpringTestSupport {

  @Autowired private ProviderService providerService;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ProviderRepository providerRepository;
  @Autowired private ModelRepository modelRepository;
  @Autowired private ProviderResourceMaterializer providerResourceMaterializer;
  @MockitoBean private SpaceAccess spaceAccess;
  @MockitoBean private HarnessTurnAuthorization harnessTurnAuthorization;
  private UUID ownerUserId;

  @BeforeEach
  void createOwner() {
    ownerUserId = UUID.randomUUID();
    jdbc.update(
        "insert into studio_user (id, username, password_hash, role) values (?, ?, 'test', 'USER')",
        ownerUserId,
        "provider-resolution-" + ownerUserId.toString().substring(0, 8));
  }

  @Test
  void connectionUpdateTakesEffectOnNextProviderResolution() {
    String name = "latest-provider-" + System.nanoTime();
    CapturingFactory openAi = new CapturingFactory();
    DatabaseProviderResolutionService resolution = resolution(openAi);

    ProviderDTO created =
        createProvider(name, "openai", "https://api.openai.com/v1", "original-secret", 12_000L);
    UUID modelId = createModel(created.getId(), name);
    ProviderRequest request =
        request(
            created,
            modelId,
            ProviderCacheControl.session(PromptCacheRetention.SHORT, "pc1-stable"));

    ProviderResolutionService.ResolvedExecution first =
        resolution.resolve(identity(), ProviderType.OPENAI, request);
    assertEquals(
        ProviderCacheControl.session(PromptCacheRetention.SHORT, "pc1-stable"),
        first.effectiveRequest().cacheControl());
    assertEquals(Duration.ofSeconds(12), first.timeoutPolicy().modelCallTimeout());
    first.openProvider(first.timeoutPolicy());
    assertEquals("original-secret", openAi.credential);
    assertEquals("https://api.openai.com/v1", openAi.descriptor.endpoint());

    ProviderUpdateDTO liveUpdate = new ProviderUpdateDTO();
    liveUpdate.setBaseUrl("https://api.openai.com/v2");
    liveUpdate.setCredential(new SecretUpdate(SecretUpdate.Operation.SET, "updated-secret"));
    liveUpdate.setModelCallTimeoutMillis(60_000L);
    liveUpdate.setModelCallIdleTimeoutMillis(120_000L);
    liveUpdate.setExpectedVersion(created.getVersion());
    providerService.updateProvider(ownerUserId, name, liveUpdate);

    ProviderResolutionService.ResolvedExecution second =
        resolution.resolve(identity(), ProviderType.OPENAI, request);
    assertEquals(Duration.ofSeconds(60), second.timeoutPolicy().modelCallTimeout());
    second.openProvider(second.timeoutPolicy());
    assertEquals("updated-secret", openAi.credential);
    assertEquals("https://api.openai.com/v2", openAi.descriptor.endpoint());
    assertEquals(2, openAi.openCount);
  }

  @Test
  void resolveFailsDeterministicallyWhenCurrentRowIsDeleted() {
    String name = "deleted-provider-" + System.nanoTime();
    CapturingFactory openAi = new CapturingFactory();
    DatabaseProviderResolutionService resolution = resolution(openAi);

    ProviderDTO created =
        createProvider(name, "openai", "https://original.example/v1", "secret", 12_000L);
    UUID modelId = createModel(created.getId(), name);
    ProviderRequest request =
        request(
            created, modelId, ProviderCacheControl.session(PromptCacheRetention.SHORT, "pc1-key"));
    jdbc.update("delete from model where owner_user_id = ? and id = ?", ownerUserId, modelId);
    providerService.deleteProvider(ownerUserId, name, created.getVersion());
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> resolution.resolve(identity(), ProviderType.OPENAI, request));
    assertTrue(
        failure.getMessage().contains("provider not found"), "当前行删除后必须确定性 not found，不得使用其他连接配置");
  }

  @Test
  void sameNameRecreateDoesNotResolveStaleFrozenProviderIdentity() {
    String name = "recreated-provider-" + System.nanoTime();
    CapturingFactory openAi = new CapturingFactory();
    DatabaseProviderResolutionService resolution = resolution(openAi);

    ProviderDTO created =
        createProvider(name, "openai", "https://first.example/v1", "first-secret", 12_000L);
    UUID modelId = createModel(created.getId(), name);
    jdbc.update("delete from model where owner_user_id = ? and id = ?", ownerUserId, modelId);
    providerService.deleteProvider(ownerUserId, name, created.getVersion());

    ProviderDTO recreated =
        createProvider(name, "openai", "https://second.example/v1", "second-secret", 30_000L);
    createModel(recreated.getId(), name);
    ProviderRequest request = request(created, modelId, ProviderCacheControl.none());
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> resolution.resolve(identity(), ProviderType.OPENAI, request));
    assertTrue(failure.getMessage().contains("provider not found"));
    assertEquals(0, openAi.openCount, "重建后的不同 provider ID 不得接管旧冻结身份");
    assertEquals(0L, recreated.getVersion(), "重建行 version 从 0 重新开始");
  }

  @Test
  void stableRefsSurviveRenameAndRejectSameNameForeignDeletedOrReboundAssets() {
    String sharedName = "same-display-" + System.nanoTime();
    CapturingFactory factory = new CapturingFactory();
    DatabaseProviderResolutionService resolution = resolution(factory);
    ProviderDTO providerA =
        createProvider(sharedName, "openai", "https://a.example/v1", "secret-a", 12_000L);
    UUID modelA = createModelForOwner(ownerUserId, providerA.getId(), sharedName, "wire-a");

    UUID otherOwner = UUID.randomUUID();
    jdbc.update(
        "insert into studio_user (id, username, password_hash, role) values (?, ?, 'test', 'USER')",
        otherOwner,
        "provider-resolution-b-" + otherOwner.toString().substring(0, 8));
    ProviderDTO providerB =
        providerService.createProvider(
            otherOwner,
            providerCreate(sharedName, "openai", "https://b.example/v1", "secret-b", 12_000L));
    UUID modelB = createModelForOwner(otherOwner, providerB.getId(), sharedName, "wire-b");

    jdbc.update("update model set name = ? where id = ?", "renamed-display", modelA);
    jdbc.update("update provider set name = ? where id = ?", "renamed-provider", providerA.getId());

    ProviderRequest frozenA =
        request(modelA, providerA.getId(), "wire-a", ProviderCacheControl.none());
    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(identity(), ProviderType.OPENAI, frozenA);
    resolved.openProvider(resolved.timeoutPolicy());
    assertEquals("secret-a", factory.credential);
    assertEquals("wire-a", resolved.effectiveRequest().model().modelId());
    assertEquals(modelA.toString(), resolved.effectiveRequest().model().modelRef());

    // Same display name for another owner never authorizes foreign refs.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            resolution.resolve(
                identityForOwner(otherOwner),
                ProviderType.OPENAI,
                request(modelA, providerA.getId(), "wire-a", ProviderCacheControl.none())));
    assertEquals(1, factory.openCount, "foreign lookup must fail before opening a provider");

    jdbc.update(
        "update provider set http_retry_status_codes = ARRAY[503] where id = ?", providerA.getId());
    assertEquals(
        List.of(503),
        providerRepository
            .findHttpRetryPolicy(providerA.getId().toString())
            .orElseThrow()
            .retryStatusCodes());
    assertThrows(
        IllegalArgumentException.class,
        () -> providerRepository.findHttpRetryPolicy("owner:provider"));

    // Deleting and recreating a same-name model creates a new asset ID and cannot take over.
    jdbc.update("delete from model where id = ?", modelB);
    jdbc.update("delete from model where id = ?", modelA);
    createModelForOwner(ownerUserId, providerA.getId(), "renamed-display", "wire-a");
    assertThrows(
        IllegalArgumentException.class,
        () -> resolution.resolve(identity(), ProviderType.OPENAI, frozenA));

    // Rebinding a surviving model to another provider is rejected by the frozen Provider ref.
    UUID replacementProviderModel =
        createModelForOwner(ownerUserId, providerA.getId(), "bound-model", "wire-c");
    ProviderRequest reboundRequest =
        request(replacementProviderModel, providerA.getId(), "wire-c", ProviderCacheControl.none());
    ProviderDTO secondProviderA =
        createProvider(
            "second-" + sharedName, "openai", "https://a2.example/v1", "secret-a2", 12_000L);
    jdbc.update(
        "update model set provider_id = ? where id = ?",
        secondProviderA.getId(),
        replacementProviderModel);
    assertThrows(
        IllegalArgumentException.class,
        () -> resolution.resolve(identity(), ProviderType.OPENAI, reboundRequest));
    assertEquals(1, factory.openCount);
  }

  @Test
  void revokedOriginalAuthorizationRejectsBeforeProviderResolution() {
    String name = "revoked-provider-" + System.nanoTime();
    CapturingFactory factory = new CapturingFactory();
    ProviderDTO created =
        createProvider(name, "openai", "https://api.openai.com/v1", "secret", 12_000L);
    UUID modelId = createModel(created.getId(), name);
    when(spaceAccess.revoked(any(TurnIdentity.class))).thenReturn(true);

    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                resolution(factory)
                    .resolve(
                        identity(),
                        ProviderType.OPENAI,
                        request(created, modelId, ProviderCacheControl.none())));

    assertEquals("turn authorization revoked", failure.getMessage());
    assertEquals(0, factory.openCount);
  }

  private ProviderCreateDTO providerCreate(
      String name, String providerType, String baseUrl, String credential, long timeoutMillis) {
    ProviderCreateDTO create = new ProviderCreateDTO();
    create.setName(name);
    create.setProviderType(ProviderType.fromWireValue(providerType));
    create.setBaseUrl(baseUrl);
    create.setCredential(
        credential == null ? null : new SecretUpdate(SecretUpdate.Operation.SET, credential));
    create.setModelCallTimeoutMillis(timeoutMillis);
    return create;
  }

  private TurnIdentity identityForOwner(UUID owner) {
    return new TurnIdentity(
        UUID.randomUUID(),
        owner,
        UUID.randomUUID(),
        new TurnIdentity.AgentRef(UUID.randomUUID(), owner, "builtin"),
        null,
        List.of(),
        UUID.randomUUID(),
        0L);
  }

  private UUID createModelForOwner(
      UUID owner, UUID providerId, String name, String upstreamModelId) {
    UUID modelId = UUID.randomUUID();
    jdbc.update(
        "insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id, config)"
            + " values (?, ?, ?, 'MODEL', ?, ?, '{\"limit\":{\"context\":32768,\"output\":4096},"
            + "\"abilities\":{\"tools\":false,\"reasoning\":false,\"inputModalities\":[\"TEXT\"]},"
            + "\"defaultVariant\":\"default\",\"variants\":[{\"id\":\"default\",\"promptCacheRetention\":\"SHORT\"}]}'::jsonb)",
        modelId,
        owner,
        name,
        providerId,
        upstreamModelId);
    return modelId;
  }

  private ProviderRequest request(
      UUID modelId, UUID providerId, String wireModel, ProviderCacheControl cacheControl) {
    return new ProviderRequest(
        descriptor(providerId.toString(), modelId.toString(), wireModel),
        new ModelVariant("default", null, cacheControl.retention(), null),
        1024,
        "Test system instruction.",
        List.of(),
        List.of(),
        cacheControl);
  }

  private static ModelDescriptor descriptor(String providerRef, String modelRef, String wireModel) {
    return new ModelDescriptor(
        providerRef,
        modelRef,
        wireModel,
        Set.of(ModelInputModality.TEXT),
        false,
        false,
        false,
        false);
  }

  private DatabaseProviderResolutionService resolution(ModelProviderFactory factory) {
    return new DatabaseProviderResolutionService(
        providerRepository, modelRepository, spaceAccess, factory, providerResourceMaterializer);
  }

  private TurnIdentity identity() {
    return new TurnIdentity(
        UUID.randomUUID(),
        ownerUserId,
        UUID.randomUUID(),
        new TurnIdentity.AgentRef(UUID.randomUUID(), ownerUserId, "builtin"),
        null,
        List.of(),
        UUID.randomUUID(),
        0L);
  }

  private ProviderDTO createProvider(
      String name, String providerType, String baseUrl, String credential, long timeoutMillis) {
    ProviderCreateDTO create = new ProviderCreateDTO();
    create.setName(name);
    create.setProviderType(ProviderType.fromWireValue(providerType));
    create.setBaseUrl(baseUrl);
    create.setCredential(
        credential == null ? null : new SecretUpdate(SecretUpdate.Operation.SET, credential));
    create.setModelCallTimeoutMillis(timeoutMillis);
    return providerService.createProvider(ownerUserId, create);
  }

  private ProviderRequest request(
      ProviderDTO provider, UUID modelId, ProviderCacheControl cacheControl) {
    String providerName = provider.getId().toString();
    String modelName = modelId.toString();
    return new ProviderRequest(
        descriptor(providerName, modelName),
        new ModelVariant("default", null, cacheControl.retention(), null),
        1024,
        "Test system instruction.",
        List.of(),
        List.of(),
        cacheControl);
  }

  private static ModelDescriptor descriptor(String providerName, String modelName) {
    return new ModelDescriptor(
        providerName,
        modelName,
        "gpt-5",
        Set.of(ModelInputModality.TEXT),
        false,
        false,
        false,
        false);
  }

  private UUID createModel(UUID providerId, String name) {
    UUID modelId = UUID.randomUUID();
    jdbc.update(
        "insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id, config)"
            + " values (?, ?, ?, 'MODEL', ?, 'gpt-5', '{\"limit\":{\"context\":32768,\"output\":4096},"
            + "\"abilities\":{\"tools\":false,\"reasoning\":false,\"inputModalities\":[\"TEXT\"]},"
            + "\"defaultVariant\":\"default\",\"variants\":[{\"id\":\"default\",\"promptCacheRetention\":\"SHORT\"}]}'::jsonb)",
        modelId,
        ownerUserId,
        "model-" + name + "-" + modelId.toString().substring(0, 8),
        providerId);
    return modelId;
  }

  /** 记录工厂收到的连接配置，验证每次解析使用当前行。 */
  private static final class CapturingFactory implements ModelProviderFactory {

    private String credential;
    private ProviderDescriptor descriptor;
    private int openCount;

    @Override
    public ModelProvider create(ProviderDescriptor descriptor, String credential) {
      this.credential = credential;
      this.descriptor = descriptor;
      openCount++;
      return (request, handler) -> {};
    }
  }
}
