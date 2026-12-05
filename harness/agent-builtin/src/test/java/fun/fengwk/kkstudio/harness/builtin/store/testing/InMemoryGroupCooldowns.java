package fun.fengwk.kkstudio.harness.builtin.store.testing;

import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessTransaction;

import java.time.Instant;

/**
 * Test-only catalog version and cooldown facts held in the shared in-memory transaction snapshot.
 */
final class InMemoryGroupCooldowns {

  private record VersionKey(String group) {}

  private record MemberKey(String group, long version, String model, String variant) {}

  private record Cooldown(long version, Instant until) {}

  private InMemoryGroupCooldowns() {}

  static void setGroupVersion(InMemoryHarnessTransaction tx, String group, long version) {
    tx.putDriverAttribute(new VersionKey(group), version);
  }

  static boolean isCooling(
      InMemoryHarnessTransaction tx, String group, long version, String model, String variant) {
    if (!tx.driverAttribute(new VersionKey(group))
        .filter(value -> value.equals(version))
        .isPresent()) {
      return false;
    }
    return tx.driverAttribute(new MemberKey(group, version, model, variant))
        .map(Cooldown.class::cast)
        .filter(value -> value.version() == version && value.until().isAfter(tx.now()))
        .isPresent();
  }

  static void freeze(
      InMemoryHarnessTransaction tx,
      String group,
      long version,
      String model,
      String variant,
      Instant until) {
    if (!tx.driverAttribute(new VersionKey(group))
        .filter(value -> value.equals(version))
        .isPresent()) {
      return;
    }
    MemberKey key = new MemberKey(group, version, model, variant);
    Cooldown previous = tx.driverAttribute(key).map(Cooldown.class::cast).orElse(null);
    if (previous == null || (previous.version() == version && previous.until().isBefore(until))) {
      tx.putDriverAttribute(key, new Cooldown(version, until));
    }
  }
}
