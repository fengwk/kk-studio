package fun.fengwk.kkstudio.platform.harness.http;

import static fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures.jsonObject;

import fun.fengwk.kkstudio.platform.catalog.dto.HarnessExecutionSelectionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelSelectionDTO;

import java.util.Map;
import java.util.UUID;

final class HarnessRuntimeRequestMapperTestSupport {

  private HarnessRuntimeRequestMapperTestSupport() {}

  static HarnessExecutionSelectionDTO executionSelection() {
    HarnessExecutionSelectionDTO selection = new HarnessExecutionSelectionDTO();
    selection.setDriver("builtin");
    selection.setSettings(jsonObject(Map.of("modelName", "gpt-5", "variant", "default")));
    return selection;
  }

  static HarnessModelSelectionDTO modelSelection() {
    HarnessModelSelectionDTO selection = new HarnessModelSelectionDTO();
    selection.setModelName("gpt-5");
    selection.setVariant("default");
    return selection;
  }

  static UUID id(long value) {
    return new UUID(0L, value);
  }

  static String idText(long value) {
    return id(value).toString();
  }
}
