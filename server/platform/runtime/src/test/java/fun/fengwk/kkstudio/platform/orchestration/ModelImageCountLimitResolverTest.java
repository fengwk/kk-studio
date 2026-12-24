package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;

import java.util.List;
import java.util.UUID;

class ModelImageCountLimitResolverTest {

  private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID PROVIDER_ID = UUID.fromString("00000000-0000-0000-0000-000000000003");
  private static final UUID AGENT_ID = UUID.fromString("00000000-0000-0000-0000-000000000020");

  private final ProviderRepository providers = mock(ProviderRepository.class);
  private final AgentAccessQuery access = mock(AgentAccessQuery.class);
  private final ModelImageCountLimitResolver resolver =
      new ModelImageCountLimitResolver(providers, access);

  @Test
  void resolvesLimitFromCurrentOwnerAndModel() {
    when(providers.getById(OWNER, PROVIDER_ID))
        .thenReturn(
            Provider.builder()
                .id(PROVIDER_ID)
                .ownerUserId(OWNER)
                .providerType(ProviderType.OPENAI)
                .baseUrl("https://api.openai.com/v1")
                .build());

    assertEquals(
        1500,
        resolver.resolve(
            runtime(
                Model.builder()
                    .id(UUID.fromString("00000000-0000-0000-0000-000000000021"))
                    .ownerUserId(OWNER)
                    .name("vision-model")
                    .kind(ModelKind.MODEL)
                    .providerId(PROVIDER_ID)
                    .build())));
    verify(providers).getById(OWNER, PROVIDER_ID);
  }

  @Test
  void takesStrictestKnownLimitAcrossGroupMembers() {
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
    when(access.groupMemberReferences(OWNER, groupId))
        .thenReturn(
            List.of(
                new AgentAccessQuery.GroupMemberReference(
                    memberA, "a", null, PROVIDER_ID, null, null, null),
                new AgentAccessQuery.GroupMemberReference(
                    memberB, "b", null, providerB, null, null, null)));

    assertEquals(
        100,
        resolver.resolve(
            runtime(
                Model.builder()
                    .id(groupId)
                    .ownerUserId(OWNER)
                    .name("group")
                    .kind(ModelKind.GROUP)
                    .groupMembers(List.of())
                    .build())));
  }

  private static AgentRuntime runtime(Model model) {
    Agent agent =
        Agent.builder()
            .id(AGENT_ID)
            .ownerUserId(OWNER)
            .name("fixture")
            .driver("builtin")
            .defaultModelId(model.id())
            .version(1L)
            .build();
    return new AgentRuntime(agent, OWNER, 1L, model, null, List.of(), null);
  }
}
