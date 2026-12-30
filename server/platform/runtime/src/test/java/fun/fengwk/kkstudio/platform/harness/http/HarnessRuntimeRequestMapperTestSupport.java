package fun.fengwk.kkstudio.platform.harness.http;

final class HarnessRuntimeRequestMapperTestSupport {

  private HarnessRuntimeRequestMapperTestSupport() {}

  static Long id(long value) {
    return value;
  }

  static String idText(long value) {
    return id(value).toString();
  }
}
