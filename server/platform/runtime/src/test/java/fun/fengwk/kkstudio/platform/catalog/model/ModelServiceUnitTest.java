package fun.fengwk.kkstudio.platform.catalog.model;

import static fun.fengwk.kkstudio.platform.catalog.model.ModelTestData.executableConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.support.AgentEditableSupport;

import java.util.concurrent.atomic.AtomicReference;

/** Unit coverage for provider-dependent model variant validation. */
class ModelServiceUnitTest {

  // 测试意图：模型保存入口拒绝超过 64 字符的 variant id，与模型组成员 variant 上限一致。
  @Test
  void rejectsVariantIdLongerThan64CharactersOnSave() {
    ModelRepository models = mock(ModelRepository.class);
    ProviderRepository providers = mock(ProviderRepository.class);
    Long owner = TestIds.next();
    when(providers.getByNameForUpdate(owner, "p"))
        .thenReturn(
            Provider.builder()
                .id(TestIds.next())
                .name("p")
                .providerType(ProviderType.OPENAI)
                .build());
    AtomicReference<Model> stored = new AtomicReference<>();
    when(models.create(any(), any()))
        .thenAnswer(
            call -> {
              stored.set(call.getArgument(1));
              return true;
            });
    when(models.getById(any(), any())).thenAnswer(call -> stored.get());
    ModelService service =
        new ModelService(
            models,
            providers,
            new AgentEditableSupport(),
            new ModelRuntimeConfigParser(JsonMapper.builder().build()),
            new ModelGroupConfigCodec(JsonMapper.builder().build()),
            TestIds.generator());

    SingleModelCreateDTO create = new SingleModelCreateDTO();
    create.setName("m");
    create.setProviderName("p");
    create.setModelId("wire-model");
    var config = executableConfig();
    config.getVariants().getFirst().setId("x".repeat(65));
    config.setDefaultVariant("x".repeat(65));
    create.setConfig(config);

    DomainException error =
        assertThrows(DomainException.class, () -> service.createModel(owner, create));
    assertEquals(DomainErrorCode.VALIDATION, error.code());
    assertEquals(
        "invalid agent model: config.variants[0].id must not exceed 64 characters",
        error.getMessage());
  }

  /** A variant must declare its cache-retention policy before persistence. */
  @Test
  void rejectsVariantWithoutCacheRetention() {
    var config = executableConfig();
    config.getVariants().getFirst().setPromptCacheRetention(null);

    assertThrows(
        DomainException.class,
        () ->
            ModelService.validateVariantCapabilities(
                "provider", ProviderType.OPENAI, "https://api.openai.com/v1", "gpt-5", config));
  }
}
