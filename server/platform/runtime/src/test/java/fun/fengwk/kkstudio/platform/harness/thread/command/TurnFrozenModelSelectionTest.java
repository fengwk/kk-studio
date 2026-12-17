package fun.fengwk.kkstudio.platform.harness.thread.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.model.provider.ProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.model.ModelTestData;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Frozen turn model selections resolve only their captured identity and protocol facts. */
class TurnFrozenModelSelectionTest {

  private static final UUID OWNER_ID = UUID.fromString("a1111111-1111-1111-1111-111111111111");
  private static final UUID OTHER_OWNER_ID =
      UUID.fromString("22222222-2222-2222-2222-222222222222");
  private static final UUID MODEL_ID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID PROVIDER_ID = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");

  private final JsonMapper mapper = JsonMapper.builder().build();
  private final TurnModelSelectionResolver resolver =
      new TurnModelSelectionResolver(
          new ModelRuntimeConfigParser(mapper),
          new ModelGroupConfigCodec(mapper),
          Map.of(ProviderType.OPENAI_RESPONSES, mock(ProviderFactory.class)));

  /**
   * A frozen snapshot keeps its owner-scoped IDs, selected provider protocol, and upstream wire ID.
   */
  @Test
  void resolvesFrozenModelIdentityProtocolAndWireId() throws Exception {
    TurnModelSelectionResolver.SelectionSnapshot selection =
        resolver.resolveFrozen(OWNER_ID, frozenModel(OWNER_ID));

    TurnModelSelectionResolver.MemberRuntime member = selection.members().getFirst();
    assertEquals(
        new FrozenModelIdentity(OWNER_ID, MODEL_ID).encode(), selection.descriptor().modelName());
    assertEquals(
        new FrozenModelIdentity(OWNER_ID, PROVIDER_ID).encode(),
        selection.descriptor().providerName());
    assertEquals("upstream-model-v7", selection.descriptor().modelId());
    assertEquals(ProviderType.OPENAI_RESPONSES, member.providerType());
    assertEquals("default", member.variant().id());
  }

  /** Frozen model ownership is checked before configuration parsing or provider resolution. */
  @Test
  void rejectsFrozenModelOwnedByAnotherUser() throws Exception {
    TurnRejection rejection =
        assertThrows(
            TurnRejection.class,
            () -> resolver.resolveFrozen(OWNER_ID, frozenModel(OTHER_OWNER_ID)));

    assertEquals("frozen model owner does not match requested owner", rejection.getMessage());
  }

  /** Non-canonical UUID text is rejected instead of being normalized into a frozen owner ID. */
  @Test
  void rejectsNonCanonicalFrozenOwnerUuid() throws Exception {
    ObjectNode model = frozenModel(OWNER_ID);
    model.put("ownerId", OWNER_ID.toString().toUpperCase(Locale.ROOT));

    TurnRejection rejection =
        assertThrows(TurnRejection.class, () -> resolver.resolveFrozen(OWNER_ID, model));

    assertEquals("invalid frozen ownerId UUID", rejection.getMessage());
  }

  /** The catalog asset UUID cannot stand in for a missing upstream wire model ID. */
  @Test
  void rejectsFrozenModelWithoutWireModelId() throws Exception {
    ObjectNode model = frozenModel(OWNER_ID);
    model.remove("modelId");

    TurnRejection rejection =
        assertThrows(TurnRejection.class, () -> resolver.resolveFrozen(OWNER_ID, model));

    assertEquals("invalid frozen wire model ID", rejection.getMessage());
  }

  private ObjectNode frozenModel(UUID ownerId) throws Exception {
    return (ObjectNode)
        mapper.readTree(
            """
        {"ownerId":"%s","id":"%s","name":"catalog-name","kind":"MODEL","version":7,
         "providerId":"%s","providerType":"openai_responses","modelId":"upstream-model-v7",
         "effectiveVariant":"default","config":%s}
        """
                .formatted(
                    ownerId,
                    MODEL_ID,
                    PROVIDER_ID,
                    new ModelRuntimeConfigParser(mapper).encode(ModelTestData.executableConfig())));
  }
}
