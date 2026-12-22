package fun.fengwk.kkstudio.platform.harness.store;

import fun.fengwk.kkstudio.harness.runtime.store.testing.HarnessStoreShellJobContract;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.UUID;

class PostgresqlShellJobTest extends HarnessStoreShellJobContract {
  @Override
  protected HarnessStore createStore() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    PostgresqlHarnessStoreFixture.seedEnvironment(new UUID(0, 901));
    return store;
  }
}
