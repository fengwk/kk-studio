package fun.fengwk.kkstudio.harness.spi.driver;

import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnCapabilities;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Driver 在调用方事务内解析的 Turn 计划。
 *
 * <p>Runtime 负责插入 candidate Entry、推进 Thread 与提交命令；{@link Accepted#install} 由 Driver
 * 使用窄提交端口在同一事务内创建私有 generation 状态并声明待调度的 Work。Runtime 不读取或强转该私有状态，由内核校验并请求 Driver Work。
 */
public sealed interface TurnResolution
    permits TurnResolution.Rejected,
        TurnResolution.Compaction,
        TurnResolution.CompactionRequired,
        TurnResolution.Accepted {

  /** 确定性拒绝：Runtime 写入 AssistantError + FAILED TURN_END，不创建 Driver 状态。 */
  record Rejected(AssistantError error) implements TurnResolution {
    public Rejected {
      error = Objects.requireNonNull(error, "error");
    }
  }

  /** 压缩 Turn：Runtime 使用中立计划创建子执行并冻结 TURN_START。 */
  record Compaction(CompactionResolution resolution) implements TurnResolution {
    public Compaction {
      resolution = Objects.requireNonNull(resolution, "resolution");
    }
  }

  /**
   * 请求预算不足：Runtime 必须先执行压缩，再以同一输入重试；不产生 ModelInvocation。COMPACTION turn 本身不得返回本结果——它已经
   * 是压缩子执行，Runtime 会记录一次契约违背日志并写入确定性的 FAILED turn（{@code TURN_RESOLVE_FAILED}），不重试同一请求。
   */
  record CompactionRequired(int conversationContextWindow) implements TurnResolution {
    public CompactionRequired {
      if (conversationContextWindow <= 0) {
        throw new IllegalArgumentException("conversationContextWindow must be positive");
      }
    }
  }

  /** 普通生成 Turn：Runtime 冻结能力并调用 {@link #install} 提交 Driver 私有状态与 Work 请求声明。 */
  non-sealed interface Accepted extends TurnResolution {

    Integer contextWindow();

    Integer maxOutputTokens();

    TurnCapabilities capabilities();

    /** Baseline or append-only context change to insert before this turn's TURN_START. */
    SystemPayload systemChange();

    /** Exact private context sent before the first user message, or null if not injected. */
    default String injectedContext() {
      return null;
    }

    /** 实际执行的执行选择；与设置一致时 Runtime 不写 executedSelection。 */
    ExecutionSelection executedSelection();

    /**
     * 在 Runtime 已插入 TURN_START / 输入 Entry 并推进 Thread 后，由 Driver 创建私有 generation 状态并声明待请求的 Work。
     * Runtime 在同一事务中校验并调度这些 Work。
     *
     * <p>必须使用调用方提供的事务提交端口；不得开启新事务或执行外部 I/O。
     */
    List<DriverWorkRequest> install(
        DriverCommit commit, UUID threadId, UUID turnStartEntryId, UUID requestHeadEntryId);
  }
}
