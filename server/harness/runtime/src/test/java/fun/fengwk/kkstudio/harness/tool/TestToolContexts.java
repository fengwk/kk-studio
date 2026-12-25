package fun.fengwk.kkstudio.harness.tool;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** 工具测试共用的执行上下文。 */
public final class TestToolContexts {

  private TestToolContexts() {}

  /** 没有绑定环境的上下文。 */
  public static ToolExecutionContext withoutEnvironment() {
    return new ToolExecutionContext(
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        Instant.EPOCH,
        TurnMediaCapabilities.NONE,
        Optional.empty());
  }
}
