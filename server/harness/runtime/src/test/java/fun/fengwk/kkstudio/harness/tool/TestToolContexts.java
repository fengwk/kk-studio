package fun.fengwk.kkstudio.harness.tool;

import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.time.Instant;
import java.util.Optional;

/** 工具测试共用的执行上下文。 */
public final class TestToolContexts {

  private TestToolContexts() {}

  /** 没有绑定环境的上下文。 */
  public static ToolExecutionContext withoutEnvironment() {
    return new ToolExecutionContext(
        TestIds.id(25001L),
        TestIds.id(25002L),
        TestIds.id(25003L),
        Instant.EPOCH,
        TurnMediaCapabilities.NONE,
        Optional.empty(),
        null);
  }
}
