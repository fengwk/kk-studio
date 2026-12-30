package fun.fengwk.kkstudio.harness.builtin.port;

import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;

import java.util.Objects;
import java.util.OptionalInt;

/**
 * 同步、无副作用、调用方事务内的 turn 解析端口：把调用方传入的 candidate {@link EntryPath} 与准入准备结果解析为当前 Agent 的 {@link
 * ModelRequestSpec}。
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
 * <p>{@code preparationJson} 是被消费用户输入携带的 Driver 解释准备结果。父 Thread 的 SUMMARY 压缩协调走 {@link
 * #resolveCompaction(EntryPath)}（candidate path 开放 COMPACTION_START，非 TURN_START）：按当前 Agent
 * 的模型解析摘要预算，且不把摘要输入写入 spec。{@code threadKind=COMPACTION} 表示压缩分支自身的请求：它继承切点处的 SYSTEM 基线与工具定义，不重新解析
 * Agent 上下文；resolver 仍按冻结身份授权并读取当前模型。普通请求在冻结前估算输入；预计加保留量超过冻结执行模型的上下文窗口时返回 {@link
 * CompactionRequired}，由调用方先压缩再重试同一请求。YOLO 不进入本端口。
 */
public interface TurnResolver {

  /** 解析一次普通模型 turn；{@code rootSessionId} 是该 Thread 不可变执行根所在会话。 */
  Result resolve(Long threadId, Long rootSessionId, EntryPath path, String preparationJson);

  /** 解析压缩分支自身的 turn：继承切点处的 SYSTEM 基线与工具定义；默认实现按普通请求解析。 */
  default Result resolveCompactionBranch(Long threadId, Long rootSessionId, EntryPath path) {
    return resolve(threadId, rootSessionId, path, null);
  }

  /** 解析父 Thread 的 SUMMARY 压缩协调预算：path 携带开放的 candidate COMPACTION_START；默认拒绝。 */
  default Result resolveCompaction(EntryPath path) {
    return new Rejected(
        new AssistantError("COMPACTION_UNSUPPORTED", "Summary compaction is not supported"));
  }

  /** 当前 Agent（含可选模型覆盖）的上下文窗口；无法解析时为空。 */
  default OptionalInt contextWindow(
      TurnIdentity.AgentRef agent, ExecutionSelection executionOverride) {
    return OptionalInt.empty();
  }

  /** 解析结果：冻结请求、确定性拒绝、压缩执行或必须先压缩的请求预算事实。 */
  sealed interface Result
      permits TurnResolver.Resolved,
          TurnResolver.Rejected,
          TurnResolver.CompactionResolved,
          TurnResolver.CompactionRequired {}

  /** 本次调用的冻结请求；上限与模型选择已由规划事务按当前 Agent 解析进 spec。 */
  record Resolved(ModelRequestSpec spec, CompactionFallback compactionFallback) implements Result {
    public Resolved(ModelRequestSpec spec) {
      this(spec, null);
    }

    public Resolved {
      spec = Objects.requireNonNull(spec, "spec");
    }
  }

  /** Resolver 在当前模型放不下、且历史模型通过授权与预算检查后签发的事务内选择依据。 */
  record CompactionFallback(ModelSelection original, ModelSelection selected) {
    public CompactionFallback {
      Objects.requireNonNull(original, "original");
      Objects.requireNonNull(selected, "selected");
    }

    /** 当前路径上最后一条带模型执行事实的助手消息；没有事实时不可回退。 */
    public static ModelSelection latestAssistantSelection(EntryPath path) {
      for (var entry : path.entries().reversed()) {
        if (entry.payload() instanceof MessagePayload message
            && message.message().role() == AgentMessageRole.ASSISTANT
            && message.assistantMetadata() != null
            && message.assistantMetadata().model() != null) {
          return message.assistantMetadata().model();
        }
      }
      return null;
    }
  }

  /** 确定性拒绝：写入 durable AssistantError barrier，不产生 ModelInvocation。 */
  record Rejected(AssistantError error) implements Result {
    public Rejected {
      error = Objects.requireNonNull(error, "error");
    }
  }

  /** 摘要压缩协调解析成功：输出预算由当前 Agent 模型与压缩配置确定。 */
  record CompactionResolved(int outputBudget) implements Result {
    public CompactionResolved {
      if (outputBudget <= 0) {
        throw new IllegalArgumentException("outputBudget must be positive");
      }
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
