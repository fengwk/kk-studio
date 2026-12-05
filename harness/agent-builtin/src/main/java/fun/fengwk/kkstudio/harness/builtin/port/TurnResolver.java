package fun.fengwk.kkstudio.harness.builtin.port;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionPreparation;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;

import java.util.Objects;
import java.util.UUID;

/**
 * 同步、无副作用、调用方事务内的 turn 解析端口：把调用方传入的 candidate {@link EntryPath} 解析为冻结的 {@link ModelRequestSpec} 与本次
 * turn 的 {@code contextWindow} / {@code maxOutputTokens}。
 *
 * <p>调用方在同一个短事务内锁 Session / Thread、捕获 queued Command 快照、分配稳定 Entry ID、构造 candidate path，并直接调用本端口；
 * Resolver 不额外开启事务，也不要求调用方传入事务句柄（Spring 的既有事务传播会 join 当前物理事务）。candidate path 是 Thread 当前 head
 * 的已持久化前缀与尚未持久化的计划 suffix（normalization / TURN_START / Message）组成的完整 root-to-head 链，已通过 EntryPath
 * 全量不变量校验。实现必须只读取最新 catalog / environment 等同库事实：不得写 store、不得产生副作用、不得发起外部 I/O、不得要求事务上下文，且不得按
 * candidate Entry ID 回查 Store（suffix 尚未持久化）。其解析结果在同一事务内直接成为 durable execution fact；不存在第二次 CAS。只有显式
 * typed 的 {@link TurnResolveTransientException}（临时基础设施失败，DB / 网络不可用）会被 Processor 在事务整体回滚后
 * reschedule；任何其它 RuntimeException、null 结果或 validator 契约失败都视为确定性失败，落成 durable AssistantError +
 * FAILED TURN_END 并结算 Join，绝不无限重排。
 *
 * <p>{@code compactionPreparation} 非空当且仅当本次是 owner COMPACTION turn：实现冻结压缩执行、摘要预算与子设置，且不把摘要输入写入
 * spec。 {@code threadKind=COMPACTION} 表示压缩分支自身的请求：它继承切点处的 SYSTEM 基线与工具定义，不重新解析
 * Agent。普通请求在冻结前估算输入；预计 加保留量超过对话与压缩模型中较小的上下文窗口时返回 {@link CompactionRequired}，由调用方先压缩再重试同一请求。YOLO
 * 不进入本端口。
 */
public interface TurnResolver {

  /** 解析一次普通 turn；{@code rootSessionId} 是该 Thread 不可变执行根所在会话。 */
  Result resolve(
      UUID threadId,
      UUID rootSessionId,
      EntryPath path,
      CompactionPreparation compactionPreparation);

  /** 解析压缩分支自身的 turn：继承切点处的 SYSTEM 基线与工具定义；默认实现按普通请求解析。 */
  default Result resolveCompactionBranch(UUID threadId, UUID rootSessionId, EntryPath path) {
    return resolve(threadId, rootSessionId, path, null);
  }

  /** 解析结果：冻结请求、确定性拒绝、压缩执行或必须先压缩的请求预算事实。 */
  sealed interface Result
      permits TurnResolver.Resolved,
          TurnResolver.Rejected,
          TurnResolver.CompactionResolved,
          TurnResolver.CompactionRequired {}

  /** The selection describes the branch choice; the spec carries the frozen routing identities. */
  record Resolved(
      ModelRequestSpec spec, int contextWindow, int maxOutputTokens, ModelSelection selection)
      implements Result {
    public Resolved(ModelRequestSpec spec, int contextWindow, int maxOutputTokens) {
      this(
          spec,
          contextWindow,
          maxOutputTokens,
          spec.groupExecution() == null
              ? ModelSelection.model(spec.model().modelName(), spec.variant().id())
              : ModelSelection.group(spec.groupExecution().groupName()));
    }

    public Resolved {
      spec = Objects.requireNonNull(spec, "spec");
      selection = Objects.requireNonNull(selection, "selection");
      if (contextWindow <= 0) {
        throw new IllegalArgumentException("contextWindow must be positive");
      }
      if (maxOutputTokens <= 0) {
        throw new IllegalArgumentException("maxOutputTokens must be positive");
      }
    }
  }

  /** 确定性拒绝：写入 durable AssistantError barrier，不产生 ModelInvocation。 */
  record Rejected(AssistantError error) implements Result {
    public Rejected {
      error = Objects.requireNonNull(error, "error");
    }
  }

  /** 压缩 turn 解析成功：冻结压缩执行选择、输出预算、窗口与子 Thread 设置。 */
  record CompactionResolved(
      ExecutionSelection execution,
      long outputBudget,
      int contextWindow,
      int maxOutputTokens,
      BranchSettings childSettings)
      implements Result {
    public CompactionResolved {
      execution = Objects.requireNonNull(execution, "execution");
      if (outputBudget <= 0L) {
        throw new IllegalArgumentException("outputBudget must be positive");
      }
      if (contextWindow <= 0) {
        throw new IllegalArgumentException("contextWindow must be positive");
      }
      if (maxOutputTokens <= 0) {
        throw new IllegalArgumentException("maxOutputTokens must be positive");
      }
      childSettings = Objects.requireNonNull(childSettings, "childSettings");
    }
  }

  /** 本次请求预计无法放入上下文预算：调用方必须先压缩，再以同一输入重试一次。 */
  record CompactionRequired(int conversationContextWindow) implements Result {
    public CompactionRequired {
      if (conversationContextWindow <= 0) {
        throw new IllegalArgumentException("conversationContextWindow must be positive");
      }
    }
  }
}
