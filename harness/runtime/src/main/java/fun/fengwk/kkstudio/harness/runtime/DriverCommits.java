package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCommit;
import fun.fengwk.kkstudio.harness.spi.driver.DriverStorage;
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

  public static DriverStorage storageOf(HarnessStore.Transaction tx, String driverId) {
    return new DriverStorage() {
      @Override
      public <T> T privateStorage(Class<T> storageType) {
        return tx.driverStorage(driverId, storageType);
      }
    };
  }

  public static DriverCommit of(HarnessStore.Transaction tx, String driverId, UUID threadId) {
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
      public void confirmExecutionExit(ExecutionExitFact expected, ExecutionExitState evidence) {
        if (!threadId.equals(expected.threadId()) || expected.kind() != ExecutionExitKind.DRIVER) {
          throw new IllegalArgumentException("Expected a Driver execution on the callback Thread");
        }
        ExecutionExitLedger.confirm(tx, expected, evidence, tx.now())
            .orElseThrow(() -> new IllegalArgumentException("Execution is not registered"));
      }

      @Override
      public <T> T privateStorage(Class<T> storageType) {
        return tx.driverStorage(driverId, storageType);
      }
    };
  }
}
