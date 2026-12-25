package fun.fengwk.kkstudio.harness.contributor.api;

import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 提供给 Tool 执行的 durable 上下文环境。
 *
 * <p>除执行时刻与可选环境绑定外，全部事实都由 Harness 在 Tool admission 前从已锁定的 Thread 与该调用的 assistant 分支读出并冻结， 因此
 * Tool、Plugin 与平台业务不必、也不得为了这些事实再查询 Harness 存储：
 *
 * <ul>
 *   <li>{@code threadId}：调用所属 Thread；
 *   <li>{@code rootSessionId}：该 Thread 不可变执行根所在会话；
 *   <li>{@code mediaCapabilities}：发起 Turn 在 TURN_START 中冻结的消费者媒体能力，是媒体可送达判定的唯一来源。
 * </ul>
 */
public record ToolExecutionContext(
    UUID invocationId,
    UUID threadId,
    UUID rootSessionId,
    Instant executedAt,
    TurnMediaCapabilities mediaCapabilities,
    Optional<BoundEnvironment> environment) {

  public ToolExecutionContext {
    Objects.requireNonNull(invocationId, "invocationId");
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(rootSessionId, "rootSessionId");
    Objects.requireNonNull(executedAt, "executedAt");
    Objects.requireNonNull(mediaCapabilities, "mediaCapabilities");
    Objects.requireNonNull(environment, "environment");
  }
}
