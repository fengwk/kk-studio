package fun.fengwk.kkstudio.platform.catalog.model;

import static fun.fengwk.kkstudio.platform.catalog.model.ModelTestData.executableConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.catalog.dto.ModelConfigDTO;

class ModelDefaultVariantResolverTest {

  /** 纯入口只依赖传入 config：override 归一化、default 回退、未声明 variant 与缺失 default 的错误语义保持。 */
  @Test
  void resolvesConfiguredVariantAgainstProvidedConfig() {
    ModelConfigDTO config = executableConfig();

    assertEquals(
        "default", ModelDefaultVariantResolver.resolveConfiguredVariant("model", null, config));
    assertEquals(
        "default",
        ModelDefaultVariantResolver.resolveConfiguredVariant("model", "  default  ", config));
    assertEquals(
        "unknown agent model variant: model=model, variant=missing",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    ModelDefaultVariantResolver.resolveConfiguredVariant(
                        "model", "missing", config))
            .getMessage());
    ModelConfigDTO noDefault = executableConfig();
    noDefault.setDefaultVariant(null);
    assertEquals(
        "model defaultVariant missing: model",
        assertThrows(
                IllegalStateException.class,
                () -> ModelDefaultVariantResolver.resolveConfiguredVariant("model", " ", noDefault))
            .getMessage());
  }
}
