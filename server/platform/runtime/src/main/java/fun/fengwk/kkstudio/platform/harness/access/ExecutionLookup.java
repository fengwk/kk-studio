package fun.fengwk.kkstudio.platform.harness.access;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.temp.TempExecutionTarget;

import java.util.Optional;

/** Platform authorization port. Empty means this execution is not currently authorized. */
@FunctionalInterface
public interface ExecutionLookup {
  Optional<Execution> find(Long executionId);

  record Execution(
      Long controlId,
      Long actor,
      Long session,
      Long rootSession,
      Long rootThread,
      Long space,
      Long environment,
      String cwd,
      @Nullable Long agent) {

    /** 向该执行的宿主临时目录发布文件时使用的目标。 */
    public TempExecutionTarget tempTarget() {
      return new TempExecutionTarget(actor, space, rootSession, rootThread, environment, cwd);
    }
  }
}
