package fun.fengwk.kkstudio.platform.harness.http;

import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelSelectionDTO;

import java.util.UUID;

final class HarnessRuntimeRequestMapperTestSupport {

  private HarnessRuntimeRequestMapperTestSupport() {}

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
