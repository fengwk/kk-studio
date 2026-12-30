package fun.fengwk.kkstudio.platform.catalog.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;

import java.util.List;

class ModelImageCountLimitResolverTest {

  private static final Long OWNER = TestIds.id(1);
  private static final Long PROVIDER_ID = TestIds.id(3);

  private final ProviderRepository providers = mock(ProviderRepository.class);
  private final ModelRepository models = mock(ModelRepository.class);
  private final ModelImageCountLimitResolver resolver =
      new ModelImageCountLimitResolver(providers, models);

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
            OWNER,
            Model.builder()
                .id(TestIds.id(21))
                .ownerUserId(OWNER)
                .name("vision-model")
                .kind(ModelKind.MODEL)
                .providerId(PROVIDER_ID)
                .build()));
    verify(providers).getById(OWNER, PROVIDER_ID);
  }

  @Test
  void takesStrictestKnownLimitAcrossGroupMembers() {
    Long groupId = TestIds.id(10);
    Long providerB = TestIds.id(13);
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
    when(models.groupMemberProviderIds(OWNER, groupId)).thenReturn(List.of(PROVIDER_ID, providerB));

    assertEquals(
        100,
        resolver.resolve(
            OWNER,
            Model.builder()
                .id(groupId)
                .ownerUserId(OWNER)
                .name("group")
                .kind(ModelKind.GROUP)
                .groupMembers(List.of())
                .build()));
  }
}
