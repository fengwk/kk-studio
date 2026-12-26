package fun.fengwk.kkstudio.harness.runtime.history;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.OpenTurn;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.spi.driver.HistoryPayloadMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * open Turn 的历史 normalization 唯一实现，并回答该 open Turn 能否按 STOPPED 关闭（{@link #stopClose}）：不能就必须按 history
 * cut 语义收尾，绝不伪造模型完成。
 */
public final class HistoryNormalization {

  private static final HistoryPayloadMapper PAYLOAD_MAPPER = new HistoryPayloadMapper();

  private HistoryNormalization() {}

  /**
   * history cut suffix：补写缺失 callIndex 的 synthetic UNKNOWN/HISTORY_CUT ToolResult 后追加
   * CANCELLED/HISTORY_CUT 的 TURN_END；不读取任何 descendant Invocation 结果，ROOT 与已关闭 TURN_END 的 path
   * 返回空列表。
   *
   * @param idAllocator 与调用方事务一致的 Entry ID 分配器
   */
  public static List<Entry> suffix(EntryPath sourcePath, Supplier<UUID> idAllocator, Instant now) {
    Objects.requireNonNull(sourcePath, "sourcePath");
    Objects.requireNonNull(idAllocator, "idAllocator");
    Objects.requireNonNull(now, "now");
    OpenTurn openTurn = sourcePath.openTurn().orElse(null);
    if (openTurn == null) {
      return List.of();
    }
    Entry turn = openTurn.start();
    UUID sessionId = sourcePath.root().sessionId();
    List<Entry> suffix = new ArrayList<>();
    UUID parentId = sourcePath.head().id();
    Entry assistant = openTurn.assistantResult();
    if (assistant != null) {
      List<ToolCallMessageContent> calls = openTurn.toolCalls();
      for (int callIndex = openTurn.toolResultCount(); callIndex < calls.size(); callIndex++) {
        UUID entryId = idAllocator.get();
        suffix.add(
            new Entry(
                entryId,
                sessionId,
                parentId,
                PAYLOAD_MAPPER.syntheticHistoryCutToolResult(
                    assistant.id(), callIndex, calls.get(callIndex)),
                now));
        parentId = entryId;
      }
    }
    UUID turnEndId = idAllocator.get();
    suffix.add(
        new Entry(
            turnEndId,
            sessionId,
            parentId,
            new TurnEndPayload(
                turn.id(), TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT, null),
            now));
    return suffix;
  }

  /** 显式 Stop 关闭一个既不属于 live Model/Tool、也不可能再被模型推进的 open Turn 的可行形状。 */
  public enum StopClose {
    /** 复用 Turn 内已有的完整 assistant 结果，只补写 STOPPED TURN_END。 */
    REUSE_ASSISTANT_RESULT,
    /** 尚无 assistant 结果且允许直接产生取消屏障：追加 ASSISTANT_ERROR(CANCELLED) 后再补写 STOPPED TURN_END。 */
    APPEND_CANCEL_BARRIER,
    /** 前缀不足以按 STOPPED 合法关闭（尚无输入的空 INPUT Turn，或工具结果缺失的 assistant 结果），只能按 history cut 收尾。 */
    HISTORY_CUT
  }

  /**
   * 判定 open Turn 能否按 STOPPED 关闭：已有 assistant 结果（含原生压缩结果）时必须工具结果完整；尚无 assistant 结果时 INPUT Turn
   * 必须先有输入（含被其接纳的通知），其它 reason 允许直接产生取消屏障。
   */
  public static StopClose stopClose(OpenTurn openTurn) {
    Objects.requireNonNull(openTurn, "openTurn");
    Entry assistant = openTurn.assistantResult();
    if (assistant == null) {
      TurnStartPayload start = (TurnStartPayload) openTurn.start().payload();
      return start.reason() == TurnStartReason.INPUT && !openTurn.hasInput()
          ? StopClose.HISTORY_CUT
          : StopClose.APPEND_CANCEL_BARRIER;
    }
    if (assistant.payload() instanceof MessagePayload) {
      // 只有 ASSISTANT MESSAGE 可能带 tool call：它的 tool 结果必须已成完整前缀。
      return openTurn.toolResultCount() == openTurn.toolCalls().size()
          ? StopClose.REUSE_ASSISTANT_RESULT
          : StopClose.HISTORY_CUT;
    }
    // ASSISTANT_ERROR / ASSISTANT_ABORTED / COMPACTION / NATIVE_COMPACTION 本身就是该 Turn 唯一且完整的结果。
    return StopClose.REUSE_ASSISTANT_RESULT;
  }
}
