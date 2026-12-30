package fun.fengwk.kkstudio.harness.api.realtime;

import fun.fengwk.kkstudio.common.time.MillisecondTime;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.tool.ToolResult;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 只用于短期 UI 重放的非 durable projection event。
 *
 * <p>每个 subtype 都包含归属 Thread、durable subject 与创建时间。可重试的 Invocation projection 还必须携带 attempt，使
 * snapshot-first 客户端能够丢弃旧 attempt 的残留片段。PostgreSQL notification adapter 将其编码为 live overlay
 * envelope；Entry、Invocation 或 Thread 的恢复逻辑不得依赖该 event 是否存在。
 */
public sealed interface RealtimeEvent
    permits RealtimeEvent.ModelDelta, RealtimeEvent.ModelCheckpoint, RealtimeEvent.ToolPartial {

  Long threadId();

  /** Realtime projection 支持的 durable subject kind；wire 名称是稳定协议事实。 */
  enum SubjectKind {
    MODEL_INVOCATION,
    TOOL_INVOCATION
  }

  /** 一条 Model Provider delta；sequence 在 attempt 内从 1 严格递增。最终完整 response 仍只进入 durable 存储。 */
  record ModelDelta(
      Long threadId,
      Long modelInvocationId,
      int attempt,
      long sequence,
      ProviderStreamEvent delta,
      Instant createdAt)
      implements RealtimeEvent {

    public ModelDelta {
      if (threadId != null && threadId <= 0) {
        throw new IllegalArgumentException("threadId must be positive");
      }
      if (modelInvocationId != null && modelInvocationId <= 0) {
        throw new IllegalArgumentException("modelInvocationId must be positive");
      }
      Objects.requireNonNull(threadId, "threadId");
      Objects.requireNonNull(modelInvocationId, "modelInvocationId");
      if (attempt <= 0) {
        throw new IllegalArgumentException("attempt must be positive");
      }
      if (sequence <= 0) {
        throw new IllegalArgumentException("sequence must be positive");
      }
      delta = Objects.requireNonNull(delta, "delta");
      createdAt =
          MillisecondTime.requireMillisecondPrecision(
              Objects.requireNonNull(createdAt, "createdAt"));
    }
  }

  /**
   * 一次已提交的 stream checkpoint：{@code sequence} 是持久化 checkpoint 覆盖到的 delta sequence。 浏览器收到后回读
   * snapshot 即可以该 checkpoint 为基线继续拼接后续 delta（追帧完成信号）。
   */
  record ModelCheckpoint(
      Long threadId, Long modelInvocationId, int attempt, long sequence, Instant createdAt)
      implements RealtimeEvent {

    public ModelCheckpoint {
      if (threadId != null && threadId <= 0) {
        throw new IllegalArgumentException("threadId must be positive");
      }
      if (modelInvocationId != null && modelInvocationId <= 0) {
        throw new IllegalArgumentException("modelInvocationId must be positive");
      }
      Objects.requireNonNull(threadId, "threadId");
      Objects.requireNonNull(modelInvocationId, "modelInvocationId");
      if (attempt <= 0) {
        throw new IllegalArgumentException("attempt must be positive");
      }
      if (sequence <= 0) {
        throw new IllegalArgumentException("sequence must be positive");
      }
      createdAt =
          MillisecondTime.requireMillisecondPrecision(
              Objects.requireNonNull(createdAt, "createdAt"));
    }
  }

  /**
   * ToolInvocation attempt 发出的 best-effort partial result。
   *
   * <p>{@code eventId} 是这条投影事件自身的稳定 identity：同一次生产恰好生成一个，重投递保留同一个，客户端据此做有界精确去重。
   */
  record ToolPartial(
      Long threadId,
      Long toolInvocationId,
      int attempt,
      UUID eventId,
      ToolResult partial,
      Instant createdAt)
      implements RealtimeEvent {

    public ToolPartial {
      if (threadId != null && threadId <= 0) {
        throw new IllegalArgumentException("threadId must be positive");
      }
      if (toolInvocationId != null && toolInvocationId <= 0) {
        throw new IllegalArgumentException("toolInvocationId must be positive");
      }
      Objects.requireNonNull(threadId, "threadId");
      Objects.requireNonNull(toolInvocationId, "toolInvocationId");
      if (attempt <= 0) {
        throw new IllegalArgumentException("attempt must be positive");
      }
      Objects.requireNonNull(eventId, "eventId");
      partial = Objects.requireNonNull(partial, "partial");
      createdAt =
          MillisecondTime.requireMillisecondPrecision(
              Objects.requireNonNull(createdAt, "createdAt"));
    }
  }
}
