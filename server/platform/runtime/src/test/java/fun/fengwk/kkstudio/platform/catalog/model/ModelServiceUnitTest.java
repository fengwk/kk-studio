package fun.fengwk.kkstudio.platform.catalog.model;

import static fun.fengwk.kkstudio.platform.catalog.model.ModelTestData.executableConfig;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;

/** Unit coverage for provider-dependent model variant validation. */
class ModelServiceUnitTest {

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
