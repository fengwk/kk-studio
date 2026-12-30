package fun.fengwk.kkstudio.harness.runtime.store.testing;

import java.util.UUID;

/** 测试用确定性实体 ID 和请求键。 */
public final class TestIds {

  private TestIds() {}

  public static Long id(long n) {
    if (n <= 0) {
      throw new IllegalArgumentException("n must be positive");
    }
    return n;
  }

  public static UUID key(long n) {
    return new UUID(0L, n);
  }
}
