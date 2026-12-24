package fun.fengwk.kkstudio.harness.builtin.runtime.store.testing;

import static org.mockito.Mockito.mock;

import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinAgentDriver;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupCooldowns;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.List;
import java.util.Objects;

/**
 * 测试 seed 取得 Builtin 私有视图的入口。
 *
 * <p>测试必须与生产代码走同一条 Runtime transaction 的 Driver storage 投影边界；私有视图不是核心事务接口的一部分。
 */
public final class BuiltinTestTransactions {

  private BuiltinTestTransactions() {}

  public static BuiltinStore builtin(HarnessStore store, HarnessStore.Transaction tx) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(tx, "tx");
    return tx.driverStorage(BuiltinExecution.DRIVER, BuiltinStore.class);
  }

  public static ModelGroupCooldowns cooldowns(HarnessStore.Transaction tx) {
    Objects.requireNonNull(tx, "tx");
    return tx.driverStorage(BuiltinExecution.DRIVER, ModelGroupCooldowns.class);
  }

  public static BuiltinAgentDriver builtinDriver(HarnessStore store, TurnResolver resolver) {
    Objects.requireNonNull(store, "store");
    return new BuiltinAgentDriver(resolver, mock(ModelProcessor.class));
  }

  public static DriverRegistry builtinRegistry(HarnessStore store, TurnResolver resolver) {
    return new DriverRegistry(List.of(builtinDriver(store, resolver), new FakeAgentDriver()));
  }

  public static DriverRegistry builtinRegistry() {
    return new DriverRegistry(
        List.of(
            new BuiltinAgentDriver(
                (threadId, rootSessionId, path, preparation, preparationJson) -> null,
                mock(ModelProcessor.class))));
  }
}
