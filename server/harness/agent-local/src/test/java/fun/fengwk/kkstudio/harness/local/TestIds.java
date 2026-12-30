package fun.fengwk.kkstudio.harness.local;

import java.util.UUID;

/** Deterministic identities for Local driver fixtures. */
final class TestIds {

  private TestIds() {}

  static Long id(long n) {
    if (n <= 0) {
      throw new IllegalArgumentException("id must be positive");
    }
    return n;
  }

  static UUID key(long n) {
    return new UUID(0L, id(n));
  }
}
