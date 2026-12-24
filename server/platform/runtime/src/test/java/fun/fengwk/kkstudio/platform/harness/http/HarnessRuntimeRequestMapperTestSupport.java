package fun.fengwk.kkstudio.platform.harness.http;

import java.util.UUID;

final class HarnessRuntimeRequestMapperTestSupport {

  private HarnessRuntimeRequestMapperTestSupport() {}

  static UUID id(long value) {
    return new UUID(0L, value);
  }

  static String idText(long value) {
    return id(value).toString();
  }
}
