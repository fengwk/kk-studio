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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.ProviderAdapter;
import fun.fengwk.kkstudio.harness.model.provider.ProviderBlockData;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.ProviderImageBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMediaCapabilities;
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
import fun.fengwk.kkstudio.harness.model.provider.impl.anthropic.AnthropicProviderAdapter;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.JdkHttpSseTransport;
import fun.fengwk.kkstudio.platform.catalog.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderConfigurationCodec;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobContent;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * {@link DatabaseProviderResolutionService} 的单元测试：不依赖 PostgreSQL，mock {@link ProviderRepository}
 * 并使用真实 {@link ProviderConfigurationCodec}，覆盖 resolve 全部分支——Provider 行缺失 / 类型非法 / factory 未注册 / 空白
 * endpoint / adapter 构造失败，opener 的 ModelProvider 构造失败，以及规划期冻结的 cache control 原样透传。
 */
class DatabaseProviderResolutionServiceTest {

  private static final UUID OWNER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID PROVIDER_ID = UUID.fromString("00000000-0000-0000-0000-000000000002");
  private static final UUID MODEL_ID = UUID.fromString("00000000-0000-0000-0000-000000000003");
  private static final String PROVIDER_DISPLAY_NAME = "test-provider";
  private static final String PROVIDER_NAME =
      new FrozenModelIdentity(OWNER_ID, PROVIDER_ID).encode();
  private static final String MODEL_NAME = new FrozenModelIdentity(OWNER_ID, MODEL_ID).encode();
  private static final String ENDPOINT = "https://example/v1";
  private final ProviderRepository repository = mock(ProviderRepository.class);
  private final ProviderConfigurationCodec configurationCodec =
      new ProviderConfigurationCodec(JsonMapper.builder().build());

  // ---------- resolve 失败路径 ----------

  @Test
  void resolveRejectsNullFrozenTypeAndRequest() {
    DatabaseProviderResolutionService resolution = resolution();
    assertThrows(
        NullPointerException.class,
        () -> resolution.resolve(null, request(ProviderCacheControl.none())));
    assertThrows(NullPointerException.class, () -> resolution.resolve(ProviderType.OPENAI, null));
  }

  @Test
  void resolveRejectsMissingProviderRow() {
    when(repository.getById(OWNER_ID, PROVIDER_ID)).thenReturn(null);
    DatabaseProviderResolutionService resolution = resolution();
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> resolution.resolve(ProviderType.OPENAI, request(ProviderCacheControl.none())));
    assertEquals("provider not found", failure.getMessage());
  }

  @Test
  void resolveRejectsMismatchedOwnersBeforeReadingProvider() {
    String foreignModel =
        new FrozenModelIdentity(UUID.fromString("00000000-0000-0000-0000-000000000004"), MODEL_ID)
            .encode();
    ProviderRequest request = requestWithIdentities(PROVIDER_NAME, foreignModel);

    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> resolution().resolve(ProviderType.OPENAI, request));

    assertEquals("provider and model owners do not match", failure.getMessage());
    verify(repository, never()).getById(any(), any());
  }

  @Test
  void resolveRejectsMalformedFrozenIdentityWithoutUnscopedLookup() {
    ProviderRequest request = requestWithIdentities("test-provider", MODEL_NAME);

    assertThrows(
        IllegalArgumentException.class, () -> resolution().resolve(ProviderType.OPENAI, request));

    verify(repository, never()).getByName(any(), anyString());
    verify(repository, never()).getById(any(), any());
  }

  @Test
  void resolveUsesFrozenOwnerAndProviderUuid() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));

    resolution(openAiFactory(PromptCacheRetention.NONE))
        .resolve(ProviderType.OPENAI, request(ProviderCacheControl.none()));

    verify(repository).getById(OWNER_ID, PROVIDER_ID);
    verify(repository, never()).getByName(any(), anyString());
  }

  @Test
  void resolveRejectsNullProviderType() {
    when(repository.getById(OWNER_ID, PROVIDER_ID)).thenReturn(provider(null, ENDPOINT));
    DatabaseProviderResolutionService resolution = resolution();
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> resolution.resolve(ProviderType.OPENAI, request(ProviderCacheControl.none())));
    assertEquals("provider type must not be null", failure.getMessage());
  }

  @Test
  void resolveRejectsFrozenProviderTypeDrift() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.ANTHROPIC, ENDPOINT));
    DatabaseProviderResolutionService resolution =
        resolution(
            factory(
                ProviderType.ANTHROPIC,
                PromptCacheRetention.SHORT,
                adapter(ProviderType.ANTHROPIC, mock(ModelProvider.class))));
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> resolution.resolve(ProviderType.OPENAI, request(ProviderCacheControl.none())));
    assertEquals("provider type drift: frozen=OPENAI current=ANTHROPIC", failure.getMessage());
  }

  @Test
  void resolveRejectsUnregisteredFactoryType() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    // 只注册了 ANTHROPIC factory，OPENAI 行没有对应 factory：resolve 必须确定性失败。
    DatabaseProviderResolutionService resolution =
        resolution(
            factory(
                ProviderType.ANTHROPIC,
                PromptCacheRetention.NONE,
                adapter(ProviderType.ANTHROPIC, mock(ModelProvider.class))));
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> resolution.resolve(ProviderType.OPENAI, request(ProviderCacheControl.none())));
    assertEquals("ProviderFactory is not registered for OPENAI", failure.getMessage());
  }

  @Test
  void resolveRejectsBlankBaseUrlAtAdmission() {
    when(repository.getById(OWNER_ID, PROVIDER_ID)).thenReturn(provider(ProviderType.OPENAI, "  "));
    DatabaseProviderResolutionService resolution =
        resolution(openAiFactory(PromptCacheRetention.SHORT));
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> resolution.resolve(ProviderType.OPENAI, request(ProviderCacheControl.none())));
    assertEquals("endpoint must not be blank", failure.getMessage());
  }

  @Test
  void resolveWrapsPersistedConfigurationFailureWithoutUntrustedCause() {
    // 意图：损坏的持久 Provider 配置可能含敏感内容；解析边界只暴露稳定定位信息，不保留原始
    // Jackson cause 或配置片段。
    Provider p =
        provider(ProviderType.OPENAI, ENDPOINT).toBuilder()
            .configJson("{\"credential\":\"sensitive-value\"")
            .build();
    when(repository.getById(OWNER_ID, PROVIDER_ID)).thenReturn(p);
    DatabaseProviderResolutionService resolution =
        resolution(openAiFactory(PromptCacheRetention.NONE));

    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> resolution.resolve(ProviderType.OPENAI, request(ProviderCacheControl.none())));

    assertEquals(
        "cannot parse provider configuration for " + PROVIDER_DISPLAY_NAME, failure.getMessage());
    assertFalse(failure.getMessage().contains("sensitive-value"));
    assertNull(failure.getCause());
  }

  @Test
  void resolveWrapsFactoryCreateFailure() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    ProviderFactory factory = factory(ProviderType.OPENAI, PromptCacheRetention.SHORT, null);
    when(factory.create(anyString())).thenThrow(new IllegalStateException("factory boom"));
    DatabaseProviderResolutionService resolution = resolution(factory);
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> resolution.resolve(ProviderType.OPENAI, request(ProviderCacheControl.none())));
    assertEquals(
        "cannot create provider adapter for " + PROVIDER_DISPLAY_NAME, failure.getMessage());
    assertNull(failure.getCause());
  }

  @Test
  void resolveRejectsNullAdapterFromFactory() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    DatabaseProviderResolutionService resolution =
        resolution(factory(ProviderType.OPENAI, PromptCacheRetention.SHORT, null));
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> resolution.resolve(ProviderType.OPENAI, request(ProviderCacheControl.none())));
    assertEquals(
        "ProviderFactory returned null adapter for " + PROVIDER_DISPLAY_NAME, failure.getMessage());
  }

  @Test
  void resolveRejectsAdapterTypeMismatch() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    // OPENAI factory 返回 GOOGLE adapter：类型不一致必须确定性失败，不能静默使用错误协议。
    DatabaseProviderResolutionService resolution =
        resolution(
            factory(
                ProviderType.OPENAI,
                PromptCacheRetention.SHORT,
                adapter(ProviderType.GOOGLE, mock(ModelProvider.class))));
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> resolution.resolve(ProviderType.OPENAI, request(ProviderCacheControl.none())));
    assertEquals("ProviderFactory returned adapter type GOOGLE for OPENAI", failure.getMessage());
  }

  // ---------- resolve 成功路径与 opener ----------

  @Test
  void resolveAcceptsAllCatalogProviderTypes() {
    // 四个 ProviderType 都必须直接从当前 catalog 领域对象解析并成功 open。
    for (ProviderType providerType : ProviderType.values()) {
      when(repository.getById(OWNER_ID, PROVIDER_ID)).thenReturn(provider(providerType, ENDPOINT));
      DatabaseProviderResolutionService resolution =
          resolution(
              factory(
                  providerType,
                  PromptCacheRetention.SHORT,
                  adapter(providerType, mock(ModelProvider.class))));
      resolution
          .resolve(providerType, request(ProviderCacheControl.none()))
          .openProvider(ModelCallTimeoutPolicy.DEFAULT);
    }
  }

  @Test
  void resolveCarriesCurrentRowFactsIntoEffectiveRequestAndOpener() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    ModelProvider modelProvider = mock(ModelProvider.class);
    ProviderAdapter adapter = adapter(ProviderType.OPENAI, modelProvider);
    DatabaseProviderResolutionService resolution =
        resolution(factory(ProviderType.OPENAI, PromptCacheRetention.SHORT, adapter));

    ProviderRequest persisted =
        request(ProviderCacheControl.session(PromptCacheRetention.SHORT, "pc-key"));
    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(ProviderType.OPENAI, persisted);

    // 有效 request 与持久 request 共享模型 / variant / 消息 / tools 与规划期冻结的 cache control。
    assertEquals(persisted.model(), resolved.effectiveRequest().model());
    assertEquals(persisted.variant(), resolved.effectiveRequest().variant());
    assertEquals(persisted.messages(), resolved.effectiveRequest().messages());
    assertEquals(persisted.tools(), resolved.effectiveRequest().tools());
    assertEquals(
        ProviderCacheControl.session(PromptCacheRetention.SHORT, "pc-key"),
        resolved.effectiveRequest().cacheControl());
    assertEquals(ModelCallTimeoutPolicy.DEFAULT, resolved.timeoutPolicy(), "config 未配置超时字段时使用默认策略");

    // opener 用冻结的连接事实构造 descriptor，并返回 adapter 创建的 ModelProvider。
    assertSame(modelProvider, resolved.openProvider(resolved.timeoutPolicy()));
    verify(adapter)
        .create(
            argThat(
                descriptor ->
                    descriptor.providerName().equals(PROVIDER_DISPLAY_NAME)
                        && descriptor.type() == ProviderType.OPENAI
                        && descriptor.endpoint().equals(ENDPOINT)
                        && descriptor
                            .modelCallTimeoutPolicy()
                            .equals(ModelCallTimeoutPolicy.DEFAULT)));
  }

  @Test
  void resolveMaterializesNestedToolResultResourcesInEffectiveRequest() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    DatabaseProviderResolutionService resolution =
        resolution(
            factory(
                ProviderType.OPENAI,
                PromptCacheRetention.SHORT,
                adapter(ProviderType.OPENAI, mock(ModelProvider.class))));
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
        resolution.resolve(ProviderType.OPENAI, persisted);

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
        "effectiveRequest must not expose nested ProviderResourceBlock to the adapter");
  }

  /** Resource conversion preserves assistant block metadata unchanged for every provider format. */
  @ParameterizedTest
  @EnumSource(ProviderReplayFormat.class)
  void resolvePreservesAssistantBlockDataThroughResourceMaterialization(
      ProviderReplayFormat format) {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    DatabaseProviderResolutionService resolution =
        resolution(
            factory(
                ProviderType.OPENAI,
                PromptCacheRetention.SHORT,
                adapter(ProviderType.OPENAI, mock(ModelProvider.class))));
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
        resolution.resolve(ProviderType.OPENAI, persisted);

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
  void openProviderRejectsNullModelProvider() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    DatabaseProviderResolutionService resolution =
        resolution(
            factory(
                ProviderType.OPENAI,
                PromptCacheRetention.SHORT,
                adapter(ProviderType.OPENAI, null)));
    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(ProviderType.OPENAI, request(ProviderCacheControl.none()));
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class, () -> resolved.openProvider(resolved.timeoutPolicy()));
    assertEquals(
        "cannot create ModelProvider for " + PROVIDER_DISPLAY_NAME + ": null provider",
        failure.getMessage());
  }

  @Test
  void openProviderWrapsAdapterCreateFailure() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    ProviderAdapter adapter = adapter(ProviderType.OPENAI, mock(ModelProvider.class));
    when(adapter.create(any(ProviderDescriptor.class)))
        .thenThrow(new IllegalStateException("adapter boom"));
    DatabaseProviderResolutionService resolution =
        resolution(factory(ProviderType.OPENAI, PromptCacheRetention.SHORT, adapter));
    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(ProviderType.OPENAI, request(ProviderCacheControl.none()));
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
    ProviderAdapter adapter = adapter(ProviderType.OPENAI, mock(ModelProvider.class));
    when(adapter.create(any(ProviderDescriptor.class))).thenThrow(new IllegalArgumentException());
    DatabaseProviderResolutionService resolution =
        resolution(factory(ProviderType.OPENAI, PromptCacheRetention.SHORT, adapter));
    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(ProviderType.OPENAI, request(ProviderCacheControl.none()));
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
    ProviderAdapter adapter = adapter(ProviderType.OPENAI, mock(ModelProvider.class));
    // 任意 adapter 异常都必须转换为无 cause 的稳定错误，不能透传实现细节。
    when(adapter.create(any(ProviderDescriptor.class)))
        .thenThrow(new IllegalArgumentException("broken adapter"));
    DatabaseProviderResolutionService resolution =
        resolution(factory(ProviderType.OPENAI, PromptCacheRetention.SHORT, adapter));
    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(ProviderType.OPENAI, request(ProviderCacheControl.none()));
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class, () -> resolved.openProvider(resolved.timeoutPolicy()));
    assertEquals("cannot create ModelProvider for " + PROVIDER_DISPLAY_NAME, failure.getMessage());
    assertNull(failure.getCause());
  }

  @Test
  void openProviderDoesNotTrustPrefixedAdapterError() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    ProviderAdapter adapter = adapter(ProviderType.OPENAI, mock(ModelProvider.class));
    // 不可信 adapter 即使伪造约定前缀，也不能绕过脱敏边界。
    IllegalArgumentException original =
        new IllegalArgumentException("cannot create ModelProvider for x: sensitive-value");
    when(adapter.create(any(ProviderDescriptor.class))).thenThrow(original);
    DatabaseProviderResolutionService resolution =
        resolution(factory(ProviderType.OPENAI, PromptCacheRetention.SHORT, adapter));
    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(ProviderType.OPENAI, request(ProviderCacheControl.none()));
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
    DatabaseProviderResolutionService resolution =
        resolution(
            factory(
                ProviderType.OPENAI,
                PromptCacheRetention.SHORT,
                adapter(ProviderType.OPENAI, mock(ModelProvider.class))));
    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(ProviderType.OPENAI, request(ProviderCacheControl.none()));
    assertEquals(ProviderCacheControl.none(), resolved.effectiveRequest().cacheControl());
  }

  /** 意图：cache control 在规划期冻结（retention + session key），resolve 只原样透传，绝不按当前配置重新规范化。 */
  @Test
  void resolvePassesFrozenCacheControlThroughUnchanged() {
    when(repository.getById(OWNER_ID, PROVIDER_ID))
        .thenReturn(provider(ProviderType.OPENAI, ENDPOINT));
    DatabaseProviderResolutionService resolution =
        resolution(
            factory(
                ProviderType.OPENAI,
                PromptCacheRetention.SHORT,
                adapter(ProviderType.OPENAI, mock(ModelProvider.class))));
    ProviderCacheControl frozen =
        ProviderCacheControl.session(PromptCacheRetention.LONG, "session-key");

    ProviderResolutionService.ResolvedExecution resolved =
        resolution.resolve(ProviderType.OPENAI, request(frozen));

    assertSame(frozen, resolved.effectiveRequest().cacheControl());
  }

  // ---------- adapter 内联媒体能力 ----------

  /** 意图：resolve 必须把当前 adapter 声明的内联媒体能力传入物化边界，让模型模态与位置能力共同决定是否内联；否则资源 只能在文本回退与媒体块之间做出与协议无关的错误选择。 */
  @Test
  void resolveMaterializesUserResourceUsingAdapterMediaCapabilities() {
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
    ProviderMediaCapabilities capabilities =
        new ProviderMediaCapabilities(
            Set.of(ModelInputModality.IMAGE), Set.of(ModelInputModality.IMAGE));
    ProviderAdapter adapter = adapter(ProviderType.OPENAI, mock(ModelProvider.class), capabilities);
    DatabaseProviderResolutionService resolution =
        resolution(
            blobManager,
            contentService,
            List.of(factory(ProviderType.OPENAI, PromptCacheRetention.SHORT, adapter)));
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
        resolution.resolve(ProviderType.OPENAI, persisted);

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
    ProviderAdapter adapter =
        new AnthropicProviderAdapter(mock(JdkHttpSseTransport.class), "test-key");
    DatabaseProviderResolutionService resolution =
        resolution(factory(ProviderType.ANTHROPIC, PromptCacheRetention.NONE, adapter));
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
          resolution.resolve(ProviderType.ANTHROPIC, persisted);
      assertEquals(baseline, resolved.effectiveRequest().baselineHasClientTools());
      assertEquals(persisted.model(), resolved.effectiveRequest().model());
      assertEquals(persisted.tools(), resolved.effectiveRequest().tools());
      assertEquals(persisted.cacheControl(), resolved.effectiveRequest().cacheControl());
      assertTrue(
          resolved.effectiveRequest().messages().stream()
              .flatMap(value -> value.contents().stream())
              .noneMatch(ProviderResourceBlock.class::isInstance));
      String body = new String(resolved.encodeRequestBody(), StandardCharsets.UTF_8);
      assertEquals(baseline, body.contains("\"name\":\"__kk_deferred_placeholder__\""));
    }
  }

  /** 意图：adapter 未声明能力时图片不得被降级成文本描述，必须在读取任何存储内容之前显式失败。 */
  @Test
  void resolveFailsExplicitlyWhenAdapterDeclaresNoMediaCapabilityForImage() {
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
    DatabaseProviderResolutionService resolution =
        resolution(
            blobManager,
            contentService,
            List.of(
                factory(
                    ProviderType.OPENAI,
                    PromptCacheRetention.SHORT,
                    adapter(ProviderType.OPENAI, mock(ModelProvider.class)))));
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

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () -> resolution.resolve(ProviderType.OPENAI, persisted));

    assertTrue(error.getMessage().contains("cannot be sent"), error.getMessage());
    verify(contentService, never()).readBlobContent(any(), anyLong(), any());
    verify(blobManager, never()).presignOriginalUrl(any());
  }

  /**
   * 意图：media 投影只由冻结请求的模型模态决定；冻结模型未声明 IMAGE 时，即使当前 adapter 声明了 USER IMAGE 能力也不得内联，
   * 必须在读取任何存储内容之前显式失败（不使用任何实时模型能力）。
   */
  @Test
  void resolveGatesMediaOnFrozenModelModalitiesNotAdapterCapabilityAlone() {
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
    ProviderMediaCapabilities capabilities =
        new ProviderMediaCapabilities(
            Set.of(ModelInputModality.IMAGE), Set.of(ModelInputModality.IMAGE));
    ProviderAdapter adapter = adapter(ProviderType.OPENAI, mock(ModelProvider.class), capabilities);
    DatabaseProviderResolutionService resolution =
        resolution(
            blobManager,
            contentService,
            List.of(factory(ProviderType.OPENAI, PromptCacheRetention.SHORT, adapter)));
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
            () -> resolution.resolve(ProviderType.OPENAI, persisted));

    assertTrue(error.getMessage().contains("model does not declare IMAGE"), error.getMessage());
    verify(contentService, never()).readBlobContent(any(), anyLong(), any());
  }

  // ---------- 测试基座 ----------

  private DatabaseProviderResolutionService resolution(ProviderFactory... factories) {
    return resolution(
        mock(StorageBlobManager.class), mock(StorageBlobContentService.class), List.of(factories));
  }

  private DatabaseProviderResolutionService resolution(
      StorageBlobManager blobManager,
      StorageBlobContentService contentService,
      List<ProviderFactory> factories) {
    return new DatabaseProviderResolutionService(
        repository,
        configurationCodec,
        factories.stream()
            .collect(
                Collectors.toUnmodifiableMap(ProviderFactory::providerType, Function.identity())),
        new ProviderResourceMaterializer(blobManager, contentService, () -> ImageInputTier.P720));
  }

  private static ProviderFactory openAiFactory(PromptCacheRetention retention) {
    return factory(
        ProviderType.OPENAI, retention, adapter(ProviderType.OPENAI, mock(ModelProvider.class)));
  }

  private static ProviderFactory factory(
      ProviderType type, PromptCacheRetention retention, ProviderAdapter adapter) {
    ProviderFactory factory = mock(ProviderFactory.class);
    when(factory.providerType()).thenReturn(type);
    when(factory.create(anyString())).thenReturn(adapter);
    return factory;
  }

  private static ProviderAdapter adapter(ProviderType type, ModelProvider modelProvider) {
    return adapter(type, modelProvider, ProviderMediaCapabilities.NONE);
  }

  /**
   * 测试意图：显式声明 adapter 的内联媒体能力，避免 mock 默认返回 {@link ProviderMediaCapabilities#NONE}
   * 造成物化路径静默退化为文本，从而掩盖真实断言。
   */
  private static ProviderAdapter adapter(
      ProviderType type, ModelProvider modelProvider, ProviderMediaCapabilities mediaCapabilities) {
    ProviderAdapter adapter = mock(ProviderAdapter.class);
    when(adapter.providerType()).thenReturn(type);
    when(adapter.mediaCapabilities()).thenReturn(mediaCapabilities);
    when(adapter.create(any(ProviderDescriptor.class))).thenReturn(modelProvider);
    return adapter;
  }

  private static Provider provider(ProviderType type, String baseUrl) {
    return Provider.builder()
        .id(PROVIDER_ID)
        .ownerUserId(OWNER_ID)
        .name(PROVIDER_DISPLAY_NAME)
        .providerType(type)
        .baseUrl(baseUrl)
        .credential("secret")
        .configJson("{}")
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
