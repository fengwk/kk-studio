package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;

import java.util.UUID;

class ModelImageCountLimitResolverTest {

  private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID PROVIDER_ID = UUID.fromString("00000000-0000-0000-0000-000000000003");

  private final ProviderRepository providers = mock(ProviderRepository.class);
  private final ModelImageCountLimitResolver resolver =
      new ModelImageCountLimitResolver(providers, JsonMapper.builder().build());

  @Test
  void resolvesLimitFromFrozenOwnerAndModelIdentity() {
    when(providers.getById(OWNER, PROVIDER_ID))
        .thenReturn(
            Provider.builder()
                .id(PROVIDER_ID)
                .ownerUserId(OWNER)
                .providerType(ProviderType.OPENAI)
                .baseUrl("https://api.openai.com/v1")
                .build());

    assertEquals(1500, resolver.resolve(snapshot(modelJson(OWNER, PROVIDER_ID, "vision-model"))));
    verify(providers).getById(OWNER, PROVIDER_ID);
  }

  @Test
  void takesStrictestKnownLimitAcrossFrozenGroupMembers() {
    UUID groupId = UUID.fromString("00000000-0000-0000-0000-000000000010");
    UUID memberA = UUID.fromString("00000000-0000-0000-0000-000000000011");
    UUID memberB = UUID.fromString("00000000-0000-0000-0000-000000000012");
    UUID providerB = UUID.fromString("00000000-0000-0000-0000-000000000013");
    when(providers.getById(OWNER, PROVIDER_ID))
        .thenReturn(
            Provider.builder()
                .id(PROVIDER_ID)
                .ownerUserId(OWNER)
                .providerType(ProviderType.OPENAI)
                .baseUrl("https://api.openai.com/v1")
                .build());
    when(providers.getById(OWNER, providerB))
        .thenReturn(
            Provider.builder()
                .id(providerB)
                .ownerUserId(OWNER)
                .providerType(ProviderType.ANTHROPIC)
                .baseUrl("https://api.anthropic.com/v1")
                .build());

    String groupJson =
        "{\"model\":{"
            + "\"id\":\""
            + groupId
            + "\",\"ownerId\":\""
            + OWNER
            + "\",\"name\":\"group\",\"kind\":\"GROUP\","
            + "\"members\":["
            + "{\"modelId\":\""
            + memberA
            + "\",\"ownerId\":\""
            + OWNER
            + "\",\"providerId\":\""
            + PROVIDER_ID
            + "\"},"
            + "{\"modelId\":\""
            + memberB
            + "\",\"ownerId\":\""
            + OWNER
            + "\",\"providerId\":\""
            + providerB
            + "\"}]}}";
    assertEquals(100, resolver.resolve(snapshot(groupJson)));
  }

  @Test
  void legacyNameOnlyBoundariesDoNotPerformCatalogLookups() {
    assertNull(resolver.resolveForModel("vision-model"));
    assertNull(resolver.resolve((BranchSettings) null));
    verifyNoMoreInteractions(providers);
  }

  private static TurnIdentity.AgentSnapshot snapshot(String parameters) {
    return new TurnIdentity.AgentSnapshot(
        UUID.fromString("00000000-0000-0000-0000-000000000020"),
        OWNER,
        "1",
        "builtin",
        new BranchSettings("assistant", new ExecutionSelection("builtin", "{}"), null),
        parameters);
  }

  private static String modelJson(UUID owner, UUID providerId, String name) {
    return "{\"model\":{\"ownerId\":\""
        + owner
        + "\",\"name\":\""
        + name
        + "\",\"kind\":\"MODEL\",\"providerId\":\""
        + providerId
        + "\"}}";
  }
}
