package fun.fengwk.kkstudio.harness.runtime.driver;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCommit;
import fun.fengwk.kkstudio.harness.spi.driver.DriverStorage;
import fun.fengwk.kkstudio.harness.spi.driver.DriverWorkRequest;
import fun.fengwk.kkstudio.harness.spi.driver.TurnResolution;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 把已打开的 store transaction 适配为 Driver 回调使用的 {@link DriverCommit}。
 *
 * <p>只转发 id 分配、事务时钟、Entry 与 ToolInvocation 插入；不引入新事务、不改变提交边界。
 */
public final class DriverCommits {

  private DriverCommits() {}

  /** Installs accepted private state and requests only Work types registered by that Driver. */
  public static void installAccepted(
      HarnessStore.Transaction tx,
      AgentDriver driver,
      UUID threadId,
      UUID startId,
      UUID headId,
      TurnResolution.Accepted accepted) {
    List<DriverWorkRequest> requests =
        List.copyOf(
            Objects.requireNonNull(
                accepted.install(of(tx, driver.id()), threadId, startId, headId),
                "Accepted.install result"));
    List<WorkTargetType> declaredWorkTypes = List.copyOf(driver.workTypes());
    for (DriverWorkRequest request : requests) {
      WorkTargetType type = request.target().type();
      if (type.equals(WorkTargetType.THREAD)
          || type.equals(WorkTargetType.TOOL)
          || type.equals(WorkTargetType.JOB)) {
        throw new IllegalStateException(
            "driver " + driver.id() + " requested kernel work type " + type);
      }
      boolean declared =
          declaredWorkTypes.stream()
              .anyMatch(
                  declaration ->
                      declaration.equals(type)
                          && declaration.rank() == type.rank()
                          && declaration.environmentAffinity() == type.environmentAffinity());
      if (!declared) {
        throw new IllegalStateException(
            "driver " + driver.id() + " requested undeclared work type " + type);
      }
      if (request.requiredEnvironmentId() != null && !type.environmentAffinity()) {
        throw new IllegalStateException(
            "driver " + driver.id() + " requested environment affinity for " + type);
      }
      if (request.requiredEnvironmentId() == null) {
        tx.work().request(request.target());
      } else {
        tx.work().request(request.target(), request.requiredEnvironmentId());
      }
    }
  }

  public static DriverStorage storageOf(HarnessStore.Transaction tx, String driverId) {
    return new DriverStorage() {
      @Override
      public <T> T privateStorage(Class<T> storageType) {
        return tx.driverStorage(driverId, storageType);
      }
    };
  }

  public static DriverCommit of(HarnessStore.Transaction tx, String driverId) {
    return new Commit(tx, driverId, invocations -> tx.tools().insert(invocations));
  }

  /**
   * Stop consumes a newly materialized batch as history without ever publishing invocation rows.
   */
  public static DriverCommit forStopResponse(
      HarnessStore.Transaction tx, String driverId, Consumer<List<ToolInvocation>> newSiblings) {
    return new Commit(tx, driverId, newSiblings);
  }

  /** 采用 Driver 声明的新 head：公共 Assistant 追加器可能已在同一事务内推进，此时只接受精确相同的 head，不能覆盖其版本。 */
  public static ThreadState adoptHead(
      HarnessStore.Transaction tx, ThreadState thread, UUID head, Instant now) {
    ThreadState current = tx.threads().find(thread.id()).orElseThrow();
    if (current.headEntryId().equals(head)) {
      return current;
    }
    if (!current.equals(thread)) {
      throw new IllegalStateException(
          "driver changed the thread without applying its declared head");
    }
    ThreadState advanced = thread.advanceHead(head, now);
    tx.threads().update(advanced);
    return advanced;
  }

  /** Returns the caller-owned transaction for atomic multi-step history writers. */
  public static HarnessStore.Transaction transactionOf(DriverCommit commit) {
    return ((Commit) commit).tx();
  }

  private record Commit(
      HarnessStore.Transaction tx, String driverId, Consumer<List<ToolInvocation>> insertTools)
      implements DriverCommit {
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
      insertTools.accept(invocations);
    }

    @Override
    public <T> T privateStorage(Class<T> storageType) {
      return tx.driverStorage(driverId, storageType);
    }
  }
}
