package fun.fengwk.kkstudio.platform.harness.store;

import fun.fengwk.kkstudio.harness.runtime.store.testing.HarnessStoreShellJobContract;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

class PostgresqlShellJobTest extends HarnessStoreShellJobContract {
  @Override
  protected HarnessStore createStore() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    PostgresqlHarnessStoreFixture.seedEnvironment(TestIds.id(901));
    return store;
  }
}
