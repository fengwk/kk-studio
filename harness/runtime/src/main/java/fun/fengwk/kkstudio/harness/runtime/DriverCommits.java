package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCommit;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 把已打开的 store transaction 适配为 Driver 回调使用的 {@link DriverCommit}。
 *
 * <p>只转发 id 分配、事务时钟、Entry 与 ToolInvocation 插入；不引入新事务、不改变提交边界。
 */
public final class DriverCommits {

  private DriverCommits() {}

  public static DriverCommit of(HarnessStore.Transaction tx, String driverId) {
    return new DriverCommit() {
      @Override
      public UUID nextId() {
        return tx.nextId();
      }

      @Override
      public Instant now() {
        return tx.now();
      }

      @Override
      public void insertEntry(Entry entry) {
        tx.entries().insert(entry);
      }

      @Override
      public void insertToolInvocations(List<ToolInvocation> invocations) {
        tx.tools().insert(invocations);
      }

      @Override
      public <T> T privateStorage(Class<T> storageType) {
        return tx.driverStorage(driverId, storageType);
      }
    };
  }
}
