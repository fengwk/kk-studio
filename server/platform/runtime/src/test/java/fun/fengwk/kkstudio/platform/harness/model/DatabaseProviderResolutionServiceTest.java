package fun.fengwk.kkstudio.platform.harness.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.ModelProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.ProviderBlockData;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderImageBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayAffinity;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayFormat;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResourceBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolDefinition;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolResultBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobContent;

import java.util.List;
import java.util.Set;
import java.util.UUID;

class DatabaseProviderResolutionServiceTest {

  private static final UUID OWNER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID PROVIDER_ID = UUID.fromString("00000000-0000-0000-0000-000000000002");
  private static final UUID MODEL_ID = UUID.fromString("00000000-0000-0000-0000-000000000003");
  private static final String PROVIDER_DISPLAY_NAME = "test-provider";
  private static final String PROVIDER_NAME = PROVIDER_ID.toString();
  private static final String MODEL_NAME = MODEL_ID.toString();
  private static final String ENDPOINT = "https://example/v1";
  private final ModelProviderFactory factory = mock(ModelProviderFactory.class);
  private final ProviderRepository repository = mock(ProviderRepository.class);
  private final ModelRepository modelRepository = mock(ModelRepository.class);
  private final SpaceAccess spaceAccess = mock(SpaceAccess.class);
  private static final TurnIdentity TURN_IDENTITY =
      new TurnIdentity(
          new UUID(0L, 11L),
          OWNER_ID,
          new UUID(0L, 12L),
          new TurnIdentity.AgentRef(new UUID(0L, 13L), OWNER_ID, "builtin"),
          null,
          List.of(),
          new UUID(0L, 14L),
          0L);

  @BeforeEach
  void stubOwnedModel() {
    when(modelRepository.getById(OWNER_ID, MODEL_ID)).thenReturn(model());
  }

  // ---------- resolve 失败路径 ----------

  @Test
  void resolveRejectsNullIdentityTypeAndRequest() {
    DatabaseProviderResolutionService resolution = resolution();
    assertThrows(
        NullPointerException.class,
        () -> resolution.resolve(null, ProviderType.OPENAI, request(ProviderCacheControl.none())));
    assertThrows(
        NullPointerException.class,
        () -> resolution.resolve(TURN_IDENTITY, null, request(ProviderCacheControl.none())));
    assertThrows(
        NullPointerException.class,
        () -> resolution.resolve(TURN_IDENTITY, ProviderType.OPENAI, null));
  }

  @Test
  void resolveRejectsMissingProviderRow() {
    when(repository.getById(OWNER_ID, PROVIDER_ID)).thenReturn(null);
    DatabaseProviderResolutionService resolution = resolution();
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                resolution.resolve(
                    TURN_IDENTITY, ProviderType.OPENAI, request(ProviderCacheControl.none())));
    assertEquals("provider not found", failure.getMessage());
  }

  @Test
  void resolveRejectsMismatchedOwnersUsingOwnerScopedReads() {
    UUID foreignModelId = UUID.fromString("00000000-0000-0000-0000-000000000004");
    UUID foreignOwnerId = UUID.fromString("00000000-0000-0000-0000-000000000099");
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    when(modelRepository.getById(OWNER_ID, foreignModelId))
        .thenReturn(
            Model.builder()
                .id(foreignModelId)
                .ownerUserId(foreignOwnerId)
                .name(model().name())
                .kind(ModelKind.MODEL)
                .providerId(PROVIDER_ID)
                .build());
    ProviderRequest request = requestWithIdentities(PROVIDER_NAME, foreignModelId.toString());

    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> resolution().resolve(TURN_IDENTITY, ProviderType.OPENAI, request));

    assertEquals("provider and model must belong to the turn agent owner", failure.getMessage());
    verify(modelRepository).getById(OWNER_ID, foreignModelId);
    verify(repository, never()).getById(eq(foreignOwnerId), any());
    verify(modelRepository, never()).getById(eq(foreignOwnerId), any());
  }

  @Test
  void resolveRejectsMalformedRefsWithoutRepositoryLookup() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            resolution()
                .resolve(
                    TURN_IDENTITY,
                    ProviderType.OPENAI,
                    requestWithIdentities("test-provider", MODEL_NAME)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            resolution()
                .resolve(
                    TURN_IDENTITY,
                    ProviderType.OPENAI,
                    requestWithIdentities(PROVIDER_NAME, "owner:asset")));

    verify(repository, never()).getByName(any(), anyString());
    verify(repository, never()).getById(any(), any());
    verify(modelRepository, never()).getById(any(), any());
  }

  @Test
  void resolveRejectsDeletedModelProviderDriftAndRevokedAuthorization() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));

    when(modelRepository.getById(OWNER_ID, MODEL_ID)).thenReturn(null);
    assertEquals(
        "model not found",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    resolution()
                        .resolve(
                            TURN_IDENTITY,
                            ProviderType.OPENAI,
                            request(ProviderCacheControl.none())))
            .getMessage());

    when(modelRepository.getById(OWNER_ID, MODEL_ID)).thenReturn(modelWith(UUID.randomUUID()));
    assertEquals(
        "model provider does not match frozen provider",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    resolution()
                        .resolve(
                            TURN_IDENTITY,
                            ProviderType.OPENAI,
                            request(ProviderCacheControl.none())))
            .getMessage());

    when(modelRepository.getById(OWNER_ID, MODEL_ID)).thenReturn(model());
    when(spaceAccess.revoked(TURN_IDENTITY)).thenReturn(true);
    assertEquals(
        "turn authorization revoked",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    resolution()
                        .resolve(
                            TURN_IDENTITY,
                            ProviderType.OPENAI,
                            request(ProviderCacheControl.none())))
            .getMessage());
  }

  @Test
  void resolveUsesFrozenOwnerAndProviderUuid() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));

    resolution().resolve(TURN_IDENTITY, ProviderType.OPENAI, request(ProviderCacheControl.none()));

    verify(repository).getById(OWNER_ID, PROVIDER_ID);
    verify(repository, never()).getByName(any(), anyString());
  }

  @Test
  void resolveRejectsFrozenProviderTypeDrift() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.ANTHROPIC, ENDPOINT));
    DatabaseProviderResolutionService resolution = resolution();
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                resolution.resolve(
                    TURN_IDENTITY, ProviderType.OPENAI, request(ProviderCacheControl.none())));
    assertEquals("provider type drift: frozen=OPENAI current=ANTHROPIC", failure.getMessage());
  }

  @Test
  void resolveRejectsBlankBaseUrlAtAdmission() {
    when(repository.getById(OWNER_ID, PROVIDER_ID)).thenReturn(provider(ProviderType.OPENAI, "  "));
    DatabaseProviderResolutionService resolution = resolution();
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                resolution.resolve(
                    TURN_IDENTITY, ProviderType.OPENAI, request(ProviderCacheControl.none())));
    assertEquals("endpoint must not be blank", failure.getMessage());
  }

  // ---------- resolve 成功路径与 opener ----------

  @Test
  void resolveAcceptsAllCatalogProviderTypes() {
    when(factory.create(any(), any())).thenReturn(mock(ModelProvider.class));
    // 四个 ProviderType 都必须直接从当前 catalog 领域对象解析并成功 open。
    for (ProviderType providerType : ProviderType.values()) {
      when(repository.getById(OWNER_ID, PROVIDER_ID)).thenReturn(provider(providerType, ENDPOINT));
      DatabaseProviderResolutionService resolution = resolution();
      resolution
          .resolve(TURN_IDENTITY, providerType, request(ProviderCacheControl.none()))
          .openProvider(ModelCallTimeoutPolicy.DEFAULT);
    }
  }

  @Test
  void resolveCarriesCurrentRowFactsIntoEffectiveRequestAndOpener() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    ModelProvider modelProvider = mock(ModelProvider.class);
    when(factory.create(any(), any())).thenReturn(modelProvider);

    DatabaseProviderResolutionService resolution = resolution();

    ProviderRequest persisted =
        request(ProviderCacheControl.session(PromptCacheRetention.SHORT, "pc-key"));
    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(TURN_IDENTITY, ProviderType.OPENAI, persisted);

    // 有效 request 与持久 request 共享模型 / variant / 消息 / tools 与规划期冻结的 cache control。
    assertEquals(persisted.model(), resolved.effectiveRequest().model());
    assertEquals(persisted.variant(), resolved.effectiveRequest().variant());
    assertEquals(persisted.messages(), resolved.effectiveRequest().messages());
    assertEquals(persisted.tools(), resolved.effectiveRequest().tools());
    assertEquals(
        ProviderCacheControl.session(PromptCacheRetention.SHORT, "pc-key"),
        resolved.effectiveRequest().cacheControl());
    assertEquals(ModelCallTimeoutPolicy.DEFAULT, resolved.timeoutPolicy(), "config 未配置超时字段时使用默认策略");

    // opener 用冻结的连接事实构造 descriptor，并返回 factory 创建的 ModelProvider。
    assertSame(modelProvider, resolved.openProvider(resolved.timeoutPolicy()));
    verify(factory)
        .create(
            argThat(
                descriptor ->
                    descriptor.providerName().equals(PROVIDER_DISPLAY_NAME)
                        && descriptor.type() == ProviderType.OPENAI
                        && descriptor.endpoint().equals(ENDPOINT)
                        && descriptor
                            .modelCallTimeoutPolicy()
                            .equals(ModelCallTimeoutPolicy.DEFAULT)),
            eq("secret"));
  }

  @Test
  void resolveMaterializesNestedToolResultResourcesInEffectiveRequest() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    DatabaseProviderResolutionService resolution = resolution();
    ProviderTextBlock sibling = new ProviderTextBlock("before");
    ProviderToolResultBlock persistedResult =
        new ProviderToolResultBlock(
            "call-1",
            "read",
            List.of(
                sibling,
                new ProviderResourceBlock(
                    new UUID(0L, 1L),
                    "scan.txt",
                    null,
                    null,
                    "tiny preview",
                    null,
                    null,
                    null,
                    null,
                    null)),
            false,
            "{\"bytes\":42}");
    ProviderRequest persisted =
        request(
            ProviderCacheControl.none(),
            List.of(new ProviderMessage(ProviderMessageRole.TOOL, List.of(persistedResult))),
            List.of());

    // 意图：验证解析服务交给后续 Provider transport 的 effectiveRequest 不包含嵌套 durable Resource。
    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(TURN_IDENTITY, ProviderType.OPENAI, persisted);

    ProviderToolResultBlock effectiveResult =
        assertInstanceOf(
            ProviderToolResultBlock.class,
            resolved.effectiveRequest().messages().get(0).contents().get(0));
    assertEquals("call-1", effectiveResult.toolCallId());
    assertEquals("read", effectiveResult.toolName());
    assertSame(sibling, effectiveResult.contents().get(0));
    assertInstanceOf(ProviderTextBlock.class, effectiveResult.contents().get(1));
    assertTrue(
        effectiveResult.contents().stream().noneMatch(ProviderResourceBlock.class::isInstance),
        "effectiveRequest must not expose nested ProviderResourceBlock to the provider");
  }

  /** Resource conversion preserves assistant block metadata unchanged for every provider format. */
  @ParameterizedTest
  @EnumSource(ProviderReplayFormat.class)
  void resolvePreservesAssistantBlockDataThroughResourceMaterialization(
      ProviderReplayFormat format) {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    DatabaseProviderResolutionService resolution = resolution();
    ProviderType providerType =
        switch (format) {
          case OPENAI_RESPONSES, OPENAI_CHAT -> ProviderType.OPENAI;
          case ANTHROPIC_MESSAGES -> ProviderType.ANTHROPIC;
          case GEMINI_CONTENT -> ProviderType.GOOGLE;
        };
    ProviderBlockData data =
        new ProviderBlockData(
            format,
            new ProviderReplayAffinity(providerType, PROVIDER_NAME, "model"),
            JsonMapper.builder().build().createObjectNode().put("opaque", format.name()));
    ProviderMessage assistant =
        new ProviderMessage(
            ProviderMessageRole.ASSISTANT,
            List.of(
                new ProviderTextBlock("answer", data),
                new ProviderThinkingBlock("reasoning", data)));
    ProviderRequest persisted =
        request(
            ProviderCacheControl.none(),
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER,
                    List.of(
                        new ProviderResourceBlock(
                            new UUID(0L, 1L),
                            "scan.txt",
                            null,
                            null,
                            "tiny",
                            null,
                            null,
                            null,
                            null,
                            null))),
                assistant),
            List.of());

    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(TURN_IDENTITY, ProviderType.OPENAI, persisted);

    List<ProviderMessage> effective = resolved.effectiveRequest().messages();
    assertEquals(2, effective.size());
    assertEquals(ProviderMessageRole.USER, effective.get(0).role());
    assertTrue(
        effective.get(0).contents().stream().noneMatch(ProviderResourceBlock.class::isInstance),
        "Resource 必须已被物化");
    assertEquals(ProviderMessageRole.ASSISTANT, effective.get(1).role());
    assertSame(assistant.contents().get(0), effective.get(1).contents().get(0));
    assertSame(assistant.contents().get(1), effective.get(1).contents().get(1));
    assertSame(data, ((ProviderTextBlock) effective.get(1).contents().get(0)).providerBlockData());
    assertSame(
        data, ((ProviderThinkingBlock) effective.get(1).contents().get(1)).providerBlockData());
  }

  @Test
  void openProviderWrapsFactoryCreateFailure() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));

    when(factory.create(any(ProviderDescriptor.class), anyString()))
        .thenThrow(new IllegalStateException("factory boom"));
    DatabaseProviderResolutionService resolution = resolution();
    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(
            TURN_IDENTITY, ProviderType.OPENAI, request(ProviderCacheControl.none()));
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class, () -> resolved.openProvider(resolved.timeoutPolicy()));
    assertEquals("cannot create ModelProvider for " + PROVIDER_DISPLAY_NAME, failure.getMessage());
    assertNull(failure.getCause());
  }

  @Test
  void openProviderWrapsIllegalArgumentExceptionWithoutMessage() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));

    when(factory.create(any(ProviderDescriptor.class), anyString()))
        .thenThrow(new IllegalArgumentException());
    DatabaseProviderResolutionService resolution = resolution();
    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(
            TURN_IDENTITY, ProviderType.OPENAI, request(ProviderCacheControl.none()));
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class, () -> resolved.openProvider(resolved.timeoutPolicy()));
    assertEquals("cannot create ModelProvider for " + PROVIDER_DISPLAY_NAME, failure.getMessage());
    assertNull(failure.getCause());
  }

  @Test
  void openProviderWrapsIllegalArgumentExceptionWithUnrelatedMessage() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));

    // 任意 factory 异常都必须转换为无 cause 的稳定错误，不能透传实现细节。
    when(factory.create(any(ProviderDescriptor.class), anyString()))
        .thenThrow(new IllegalArgumentException("broken factory"));
    DatabaseProviderResolutionService resolution = resolution();
    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(
            TURN_IDENTITY, ProviderType.OPENAI, request(ProviderCacheControl.none()));
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class, () -> resolved.openProvider(resolved.timeoutPolicy()));
    assertEquals("cannot create ModelProvider for " + PROVIDER_DISPLAY_NAME, failure.getMessage());
    assertNull(failure.getCause());
  }

  @Test
  void openProviderDoesNotTrustPrefixedFactoryError() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));

    // 不可信 factory 即使伪造约定前缀，也不能绕过脱敏边界。
    IllegalArgumentException original =
        new IllegalArgumentException("cannot create ModelProvider for x: sensitive-value");
    when(factory.create(any(ProviderDescriptor.class), anyString())).thenThrow(original);
    DatabaseProviderResolutionService resolution = resolution();
    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(
            TURN_IDENTITY, ProviderType.OPENAI, request(ProviderCacheControl.none()));
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class, () -> resolved.openProvider(resolved.timeoutPolicy()));
    assertEquals("cannot create ModelProvider for " + PROVIDER_DISPLAY_NAME, failure.getMessage());
    assertFalse(failure.getMessage().contains("sensitive-value"));
    assertNull(failure.getCause());
  }

  // ---------- 冻结 cache control 透传 ----------

  @Test
  void resolveKeepsNoneCacheControlUnchanged() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    DatabaseProviderResolutionService resolution = resolution();
    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(
            TURN_IDENTITY, ProviderType.OPENAI, request(ProviderCacheControl.none()));
    assertEquals(ProviderCacheControl.none(), resolved.effectiveRequest().cacheControl());
  }

  /** 意图：cache control 在规划期冻结（retention + session key），resolve 只原样透传，绝不按当前配置重新规范化。 */
  @Test
  void resolvePassesFrozenCacheControlThroughUnchanged() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    DatabaseProviderResolutionService resolution = resolution();
    ProviderCacheControl frozen =
        ProviderCacheControl.session(PromptCacheRetention.LONG, "session-key");

    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(TURN_IDENTITY, ProviderType.OPENAI, request(frozen));

    assertSame(frozen, resolved.effectiveRequest().cacheControl());
  }

  // ---------- 协议内联媒体能力 ----------

  /** 意图：resolve 必须把当前协议声明的内联媒体能力传入物化边界，让模型模态与位置能力共同决定是否内联；否则资源 只能在文本回退与媒体块之间做出与协议无关的错误选择。 */
  @Test
  void resolveMaterializesUserResourceUsingProtocolMediaCapabilities() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    UUID blobId = new UUID(0L, 1L);
    StorageBlob blob = new StorageBlob();
    blob.setId(blobId);
    blob.setMediaType("image/png");
    blob.setSizeBytes(3L);
    blob.setWidth(1L);
    blob.setHeight(1L);
    blob.setRefCount(1);
    when(blobManager.getBlob(blobId)).thenReturn(blob);
    when(contentService.readBlobContent(
            eq(blobId), eq(ProviderInlineBlobReader.Limits.DEFAULT.maxBlobBytes()), any()))
        .thenReturn(new StorageBlobContent(blobId, new byte[] {0, 1, 2}, "image/png", 3L));

    DatabaseProviderResolutionService resolution = resolution(blobManager, contentService);
    ProviderRequest persisted =
        request(
            ProviderCacheControl.none(),
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER,
                    List.of(
                        new ProviderResourceBlock(
                            blobId,
                            "scan.png",
                            null,
                            null,
                            "tiny",
                            ImageInputTier.ORIGINAL,
                            null,
                            null,
                            null,
                            null)))),
            List.of(),
            Set.of(ModelInputModality.IMAGE));

    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(TURN_IDENTITY, ProviderType.OPENAI, persisted);

    ProviderImageBlock image =
        assertInstanceOf(
            ProviderImageBlock.class,
            resolved.effectiveRequest().messages().get(0).contents().get(1));
    assertEquals("data:image/png;base64,AAEC", image.source());
  }

  /** 资源物化必须保留工具基线事实，否则真正发送的 Anthropic 请求会丢失 deferred-tool lane。 */
  @Test
  void resolvePreservesBaselineClientToolFactThroughResourceMaterialization() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.ANTHROPIC, ENDPOINT));

    DatabaseProviderResolutionService resolution = resolution();
    ModelDescriptor model =
        new ModelDescriptor(
            PROVIDER_NAME,
            MODEL_NAME,
            "model",
            Set.of(ModelInputModality.TEXT),
            true,
            false,
            true,
            false);
    ProviderMessage message =
        new ProviderMessage(
            ProviderMessageRole.USER,
            List.of(
                new ProviderResourceBlock(
                    new UUID(0L, 1L),
                    "scan.txt",
                    null,
                    null,
                    "tiny preview",
                    null,
                    null,
                    null,
                    null,
                    null)));
    ProviderToolDefinition tool =
        new ProviderToolDefinition("read", "Read a file", "{\"type\":\"object\"}");
    for (boolean baseline : new boolean[] {true, false}) {
      ProviderRequest persisted =
          new ProviderRequest(
              model,
              new ModelVariant("default", null, PromptCacheRetention.NONE, null),
              1024,
              "Test system instruction.",
              List.of(message),
              List.of(tool),
              ProviderCacheControl.none(),
              baseline);
      ProviderResolutionService.ResolvedExecution resolved =
          resolution.resolve(TURN_IDENTITY, ProviderType.ANTHROPIC, persisted);
      assertEquals(baseline, resolved.effectiveRequest().baselineHasClientTools());
      assertEquals(persisted.model(), resolved.effectiveRequest().model());
      assertEquals(persisted.tools(), resolved.effectiveRequest().tools());
      assertEquals(persisted.cacheControl(), resolved.effectiveRequest().cacheControl());
      assertTrue(
          resolved.effectiveRequest().messages().stream()
              .flatMap(value -> value.contents().stream())
              .noneMatch(ProviderResourceBlock.class::isInstance));
    }
  }

  /**
   * 意图：media 投影只由冻结请求的模型模态决定；冻结模型未声明 IMAGE 时，即使当前协议声明了 USER IMAGE 能力也不得内联，
   * 必须在读取任何存储内容之前显式失败（不使用任何实时模型能力）。
   */
  @Test
  void resolveGatesMediaOnFrozenModelModalitiesNotProtocolCapabilityAlone() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    UUID blobId = new UUID(0L, 1L);
    StorageBlob blob = new StorageBlob();
    blob.setId(blobId);
    blob.setMediaType("image/png");
    blob.setSizeBytes(3L);
    blob.setRefCount(1);
    when(blobManager.getBlob(blobId)).thenReturn(blob);

    DatabaseProviderResolutionService resolution = resolution(blobManager, contentService);
    ProviderRequest persisted =
        request(
            ProviderCacheControl.none(),
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER,
                    List.of(
                        new ProviderResourceBlock(
                            blobId,
                            "scan.png",
                            null,
                            null,
                            "tiny",
                            ImageInputTier.ORIGINAL,
                            null,
                            null,
                            null,
                            null)))),
            List.of(),
            Set.of(ModelInputModality.TEXT));

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () -> resolution.resolve(TURN_IDENTITY, ProviderType.OPENAI, persisted));

    assertTrue(error.getMessage().contains("model does not declare IMAGE"), error.getMessage());
    verify(contentService, never()).readBlobContent(any(), anyLong(), any());
  }

  // ---------- 测试基座 ----------

  private DatabaseProviderResolutionService resolution() {
    return resolution(mock(StorageBlobManager.class), mock(StorageBlobContentService.class));
  }

  private DatabaseProviderResolutionService resolution(
      StorageBlobManager blobManager, StorageBlobContentService contentService) {
    return new DatabaseProviderResolutionService(
        repository,
        modelRepository,
        spaceAccess,
        factory,
        new ProviderResourceMaterializer(
            blobManager,
            contentService,
            () -> ImageInputTier.P720,
            TestImageModelViews.of(contentService)));
  }

  private static Provider provider(ProviderType type, String baseUrl) {
    return Provider.builder()
        .id(PROVIDER_ID)
        .ownerUserId(OWNER_ID)
        .name(PROVIDER_DISPLAY_NAME)
        .providerType(type)
        .baseUrl(baseUrl)
        .credential("secret")
        .build();
  }

  private static Model model() {
    return modelWith(PROVIDER_ID);
  }

  private static Model modelWith(UUID providerId) {
    return Model.builder()
        .id(MODEL_ID)
        .ownerUserId(OWNER_ID)
        .name("catalog-display-name")
        .kind(ModelKind.MODEL)
        .providerId(providerId)
        .modelId("different-current-wire")
        .build();
  }

  private static ProviderRequest requestWithIdentities(String providerName, String modelName) {
    return new ProviderRequest(
        new ModelDescriptor(
            providerName,
            modelName,
            "model",
            Set.of(ModelInputModality.TEXT),
            false,
            false,
            false,
            false),
        new ModelVariant("default", null, PromptCacheRetention.NONE, null),
        1024,
        "Test system instruction.",
        List.of(),
        List.of(),
        ProviderCacheControl.none());
  }

  private static ProviderRequest request(ProviderCacheControl cacheControl) {
    return request(cacheControl, List.of(), List.of());
  }

  private static ProviderRequest request(
      ProviderCacheControl cacheControl,
      List<ProviderMessage> messages,
      List<ProviderToolDefinition> tools) {
    return request(cacheControl, messages, tools, Set.of(ModelInputModality.TEXT));
  }

  private static ProviderRequest request(
      ProviderCacheControl cacheControl,
      List<ProviderMessage> messages,
      List<ProviderToolDefinition> tools,
      Set<ModelInputModality> inputModalities) {
    return new ProviderRequest(
        new ModelDescriptor(
            PROVIDER_NAME, MODEL_NAME, "model", inputModalities, false, false, false, false),
        new ModelVariant("default", null, cacheControl.retention(), null),
        1024,
        "Test system instruction.",
        messages,
        tools,
        cacheControl);
  }
}
