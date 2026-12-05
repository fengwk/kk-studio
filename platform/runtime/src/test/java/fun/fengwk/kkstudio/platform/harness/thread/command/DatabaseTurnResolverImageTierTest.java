package fun.fengwk.kkstudio.platform.harness.thread.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.provider.ProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.runtime.compaction.TokenEstimator;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser.ParsedAgentModelConfig;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.harness.task.CurrentEnvironmentContext;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

class DatabaseTurnResolverImageTierTest {

  private static final UUID THREAD_ID = id(1);
  private static final UUID SESSION_ID = id(2);
  private static final UUID ACTOR_ID = id(3);
  private static final UUID AGENT_ID = id(4);
  private static final UUID MODEL_ID = id(5);
  private static final UUID PROVIDER_ID = id(6);
  private static final UUID ROOT_ID = id(7);
  private static final UUID TURN_START_ID = id(8);
  private static final UUID TURN_ID = id(9);
  private static final Instant NOW = Instant.parse("2026-08-02T00:00:00Z");

  @Test
  void readsCurrentImageTierForEachFrozenRequestWithoutChangingOlderSpec() {
    SystemSettingsSnapshot settings = new SystemSettingsSnapshot(settings(ImageInputTier.P720));
    ModelRuntimeConfigParser modelConfigParser = mock(ModelRuntimeConfigParser.class);
    DatabaseAgentTurnContextResolver contextResolver = mock(DatabaseAgentTurnContextResolver.class);
    ProviderFactory providerFactory = mock(ProviderFactory.class);
    when(providerFactory.providerType()).thenReturn(ProviderType.OPENAI);
    ParsedAgentModelConfig parsed =
        new ParsedAgentModelConfig(
            4096,
            1024,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            false,
            List.of(new ModelVariant("default", null, PromptCacheRetention.NONE, null)),
            "default",
            null);
    when(modelConfigParser.parse("{\"frozen\":\"config\"}")).thenReturn(parsed);
    when(contextResolver.resolve(any(), any(), any(), any(), any())).thenReturn(context());

    DatabaseTurnResolver resolver =
        new DatabaseTurnResolver(
            mock(AgentRepository.class),
            mock(ModelRepository.class),
            mock(ProviderRepository.class),
            modelConfigParser,
            mock(ModelGroupConfigCodec.class),
            Map.of(ProviderType.OPENAI, providerFactory),
            () -> new CompactionConfig(20_000),
            () -> null,
            contextResolver,
            (path, messages) -> TokenEstimator.estimateRequestTokens(path, messages),
            settings);

    EntryPath acceptedPath = acceptedPath();
    TurnResolver.Result firstResult = resolver.resolve(THREAD_ID, SESSION_ID, acceptedPath, null);
    ModelRequestSpec first =
        assertInstanceOf(TurnResolver.Resolved.class, firstResult, firstResult.toString()).spec();
    assertEquals(ImageInputTier.P720, first.imageInputTier());

    settings.replace(settings(ImageInputTier.P1080));
    ModelRequestSpec next =
        assertInstanceOf(
                TurnResolver.Resolved.class,
                resolver.resolve(THREAD_ID, SESSION_ID, acceptedPath, null))
            .spec();

    assertEquals(ImageInputTier.P1080, next.imageInputTier());
    assertEquals(ImageInputTier.P720, first.imageInputTier());
  }

  private static AgentTurnContext context() {
    Agent agent = Agent.builder().ownerUserId(ACTOR_ID).name("assistant").build();
    return new AgentTurnContext(
        agent,
        new AgentConfigDTO(),
        CurrentEnvironmentContext.none(),
        List.of(),
        List.of(),
        List.of(),
        "system");
  }

  private static EntryPath acceptedPath() {
    BranchSettings branchSettings =
        new BranchSettings(
            "assistant", BuiltinExecution.of(new ModelSelection("model", "default")));
    TurnIdentity identity =
        new TurnIdentity(
            TURN_ID,
            ACTOR_ID,
            new TurnIdentity.AgentSnapshot(
                AGENT_ID,
                ACTOR_ID,
                "1",
                BuiltinExecution.DRIVER,
                branchSettings,
                "{\"model\":{\"ownerId\":\""
                    + ACTOR_ID
                    + "\",\"id\":\""
                    + MODEL_ID
                    + "\",\"kind\":\"MODEL\",\"version\":1,\"name\":\"model\",\"providerId\":\""
                    + PROVIDER_ID
                    + "\",\"providerType\":\"openai\",\"config\":{\"frozen\":\"config\"},\"variant\":\"default\",\"wireModelId\":\"wire-model\"}}"),
            null,
            "accepted",
            ROOT_ID);
    return new EntryPath(
        List.of(
            new Entry(ROOT_ID, SESSION_ID, null, new RootPayload(branchSettings), NOW),
            new Entry(
                TURN_START_ID,
                SESSION_ID,
                ROOT_ID,
                new TurnStartPayload(
                    TurnStartReason.INPUT,
                    branchSettings,
                    THREAD_ID,
                    null,
                    null,
                    null,
                    null,
                    null,
                    identity),
                NOW.plusSeconds(1))));
  }

  private static SystemSettings settings(ImageInputTier imageTier) {
    SystemSettings.StorageMedia defaults = SystemSettingsTestFixture.DEFAULT.storageMedia();
    SystemSettings.StorageMedia storageMedia =
        new SystemSettings.StorageMedia(
            defaults.uploadExpiresSeconds(),
            defaults.s3PresignDefaultExpiresSeconds(),
            defaults.s3PresignMaxExpiresSeconds(),
            defaults.canvasMediaProcessTimeoutMillis(),
            defaults.thumbnailMaxDimension(),
            defaults.thumbnailQuality(),
            imageTier,
            defaults.temporaryResourceTtlSeconds(),
            defaults.temporaryResourceCleanupIntervalSeconds(),
            defaults.maxImagesPerRequest());
    return new SystemSettings(
        SystemSettingsTestFixture.DEFAULT.tool(),
        SystemSettingsTestFixture.DEFAULT.aiRuntime(),
        SystemSettingsTestFixture.DEFAULT.environment(),
        SystemSettingsTestFixture.DEFAULT.backendNetwork(),
        storageMedia,
        SystemSettingsTestFixture.DEFAULT.mux(),
        SystemSettingsTestFixture.DEFAULT.advanced());
  }

  private static UUID id(long value) {
    return new UUID(0, value);
  }
}
