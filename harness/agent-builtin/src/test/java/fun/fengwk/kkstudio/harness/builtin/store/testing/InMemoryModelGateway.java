package fun.fengwk.kkstudio.harness.builtin.store.testing;

import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessTransaction;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

/** Test model gateway with catalog group-version setup for private-store cooldown tests. */
public abstract class InMemoryModelGateway implements ModelGateway {

  public void setGroupVersion(HarnessStore.Transaction transaction, String group, long version) {
    if (!(transaction instanceof InMemoryHarnessTransaction memory)) {
      throw new IllegalArgumentException("expected in-memory transaction");
    }
    InMemoryGroupCooldowns.setGroupVersion(memory, group, version);
  }
}
