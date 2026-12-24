package fun.fengwk.kkstudio.platform.harness.thread.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.provider.ProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery.GroupMemberReference;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser.ParsedAgentModelConfig;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Current turn model selections resolve owner-scoped Model rows into runtime protocol facts. */
class TurnFrozenModelSelectionTest {

  private static final UUID OWNER_ID = UUID.fromString("a1111111-1111-1111-1111-111111111111");
  private static final UUID OTHER_OWNER_ID =
      UUID.fromString("22222222-2222-2222-2222-222222222222");
  private static final UUID MODEL_ID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID PROVIDER_ID = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
  private static final String CONFIG = "model-config";

  private final JsonMapper mapper = JsonMapper.builder().build();
  private final ModelRuntimeConfigParser parser = mock(ModelRuntimeConfigParser.class);
  private final AgentAccessQuery access = mock(AgentAccessQuery.class);
  private final TurnModelSelectionResolver resolver =
      new TurnModelSelectionResolver(
          parser,
          new ModelGroupConfigCodec(mapper),
          Map.of(ProviderType.OPENAI_RESPONSES, mock(ProviderFactory.class)),
          access);

  @Test
  void resolvesOwnerScopedModelIdentityProtocolAndWireId() {
    when(parser.parse(CONFIG))
        .thenReturn(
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
                null));
    when(access.providerType(OWNER_ID, PROVIDER_ID))
        .thenReturn(ProviderType.OPENAI_RESPONSES.wireValue());

    TurnModelSelectionResolver.SelectionSnapshot selection =
        resolver.resolve(OWNER_ID, model(OWNER_ID, PROVIDER_ID, "upstream-model-v7"), "default");

    TurnModelSelectionResolver.MemberRuntime member = selection.members().getFirst();
    assertEquals(
        new FrozenModelIdentity(OWNER_ID, MODEL_ID).encode(), selection.descriptor().modelName());
    assertEquals(
        new FrozenModelIdentity(OWNER_ID, PROVIDER_ID).encode(),
        selection.descriptor().providerName());
    assertEquals("upstream-model-v7", selection.descriptor().modelId());
    assertEquals(ProviderType.OPENAI_RESPONSES, member.providerType());
    assertEquals("default", member.variant().id());
    assertNull(selection.group());
  }

  @Test
  void rejectsModelOwnedByAnotherUser() {
    TurnRejection rejection =
        assertThrows(
            TurnRejection.class,
            () ->
                resolver.resolve(OWNER_ID, model(OTHER_OWNER_ID, PROVIDER_ID, "wire"), "default"));

    assertEquals("current model owner does not match Agent owner", rejection.getMessage());
  }

  @Test
  void rejectsModelWithoutProviderOrWireModelId() {
    TurnRejection missingProvider =
        assertThrows(
            TurnRejection.class,
            () -> resolver.resolve(OWNER_ID, model(OWNER_ID, null, "wire"), "default"));
    assertEquals("model provider is unavailable: catalog-name", missingProvider.getMessage());

    when(parser.parse(CONFIG))
        .thenReturn(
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
                null));
    when(access.providerType(OWNER_ID, PROVIDER_ID))
        .thenReturn(ProviderType.OPENAI_RESPONSES.wireValue());
    TurnRejection missingWireId =
        assertThrows(
            TurnRejection.class,
            () -> resolver.resolve(OWNER_ID, model(OWNER_ID, PROVIDER_ID, null), "default"));
    assertEquals("invalid model wire ID: catalog-name", missingWireId.getMessage());
  }

  @Test
  void rejectsUnknownVariant() {
    when(parser.parse(CONFIG))
        .thenReturn(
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
                null));
    when(access.providerType(OWNER_ID, PROVIDER_ID))
        .thenReturn(ProviderType.OPENAI_RESPONSES.wireValue());

    TurnRejection rejection =
        assertThrows(
            TurnRejection.class,
            () -> resolver.resolve(OWNER_ID, model(OWNER_ID, PROVIDER_ID, "wire"), "missing"));

    assertEquals("model variant not found: catalog-name variant=missing", rejection.getMessage());
  }

  @Test
  void groupUsesSmallestContextAndOnlySharedInputModalities() {
    when(parser.parse("wide"))
        .thenReturn(
            config(8192, Set.of(ModelInputModality.TEXT, ModelInputModality.IMAGE), "high"));
    when(parser.parse("narrow")).thenReturn(config(4096, Set.of(ModelInputModality.TEXT), "low"));
    when(access.groupMemberReferences(OWNER_ID, MODEL_ID))
        .thenReturn(List.of(member("first", "high", "wide"), member("second", "low", "narrow")));

    TurnModelSelectionResolver.SelectionSnapshot selection =
        resolver.resolve(
            OWNER_ID, group("{\"fallbackStatusCodes\":[429],\"cooldownSeconds\":30}"), null);

    assertEquals(
        List.of("high", "low"),
        selection.members().stream().map(member -> member.variant().id()).toList());
    assertEquals(4096, selection.contextWindow());
    assertEquals(Set.of(ModelInputModality.TEXT), selection.descriptor().inputModalities());
    assertEquals(
        new FrozenModelIdentity(OWNER_ID, MODEL_ID).encode(), selection.descriptor().modelName());
    assertEquals(30, selection.group().cooldownSeconds());
  }

  @Test
  void rejectsGroupThatCannotRun() {
    String valid = "{\"fallbackStatusCodes\":[429],\"cooldownSeconds\":30}";
    when(parser.parse("text")).thenReturn(config(4096, Set.of(ModelInputModality.TEXT), "default"));
    when(parser.parse("image"))
        .thenReturn(config(4096, Set.of(ModelInputModality.IMAGE), "default"));

    when(access.groupMemberReferences(OWNER_ID, MODEL_ID))
        .thenReturn(List.of(member("first", "default", "text"), member("second", "gone", "text")));
    assertEquals(
        "model variant not found: second variant=gone", groupRejection(valid).getMessage());

    when(access.groupMemberReferences(OWNER_ID, MODEL_ID))
        .thenReturn(
            List.of(member("first", "default", "text"), member("second", "default", "image")));
    assertEquals(
        "model group members have no common input modality: catalog-name",
        groupRejection(valid).getMessage());
    assertEquals(
        "invalid model group configuration: group.cooldownSeconds must be a non-negative integer",
        groupRejection("{\"fallbackStatusCodes\":[429],\"cooldownSeconds\":-1}").getMessage());
  }

  private TurnRejection groupRejection(String configJson) {
    return assertThrows(
        TurnRejection.class, () -> resolver.resolve(OWNER_ID, group(configJson), null));
  }

  private static ParsedAgentModelConfig config(
      int context, Set<ModelInputModality> modalities, String variant) {
    return new ParsedAgentModelConfig(
        context,
        1024,
        modalities,
        true,
        true,
        false,
        false,
        List.of(new ModelVariant(variant, null, PromptCacheRetention.NONE, null)),
        variant,
        null);
  }

  private static GroupMemberReference member(String name, String variant, String config) {
    return new GroupMemberReference(
        UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)),
        name,
        variant,
        PROVIDER_ID,
        ProviderType.OPENAI_RESPONSES.wireValue(),
        "wire-" + name,
        config);
  }

  private static Model group(String configJson) {
    return Model.builder()
        .id(MODEL_ID)
        .ownerUserId(OWNER_ID)
        .name("catalog-name")
        .kind(ModelKind.GROUP)
        .version(7L)
        .groupConfigJson(configJson)
        .build();
  }

  private static Model model(UUID owner, UUID providerId, String wireModelId) {
    return Model.builder()
        .id(MODEL_ID)
        .ownerUserId(owner)
        .name("catalog-name")
        .kind(ModelKind.MODEL)
        .version(7L)
        .providerId(providerId)
        .modelId(wireModelId)
        .configJson(CONFIG)
        .build();
  }
}
