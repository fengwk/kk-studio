package fun.fengwk.kkstudio.harness.runtime.store.testing;

import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

class InMemoryShellJobTest extends HarnessStoreShellJobContract {
  @Override
  protected HarnessStore createStore() {
    return new InMemoryHarnessStore();
  }
}
