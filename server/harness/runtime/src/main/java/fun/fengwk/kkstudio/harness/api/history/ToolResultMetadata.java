package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.tool.ToolInputReceipt;

import java.util.Objects;

/**
 * ToolResult MESSAGE 的稳定 metadata。
 *
 * <p>{@code invocationId} 是产生本结果的 ToolInvocation ID：Runtime 物化任何真实结果（成功或失败/取消）时都从权威 invocation
 * 事实写入，Terminal 调用行随后被物理删除，因此它是清理后按原调用 ID 反查历史、核验原 Thread/父链的唯一坐标。synthetic 结果（history
 * normalization 补写）没有原调用，必须为 null。
 *
 * <p>{@code assistantEntryId} 是产生 ToolCall 的 ASSISTANT Entry；{@code callIndex} 是该 Assistant
 * response 内 ToolCall 的位置下标。synthetic 结果必须携带 {@code reason=HISTORY_CUT} 且为 {@code
 * status=UNKNOWN}；真实结果不允许携带 reason。
 *
 * <p>{@code inputReceipt} 是内部人工输入工具（{@code ask_user}）回答的 durable 提交回执：Invocation 行在结果物化后被物理删除，
 * 因此已接受回答的 submissionId / actorId / acceptedAt 随结果一起迁入 Entry 元数据，绝不写入业务 {@code
 * detailsJson}。synthetic 结果不携带回执。工具名称由同一结果的 {@code tool_result} 内容承载。
 */
public record ToolResultMetadata(
    Long invocationId,
    Long assistantEntryId,
    int callIndex,
    ToolResultStatus status,
    ToolResultReason reason,
    ToolInputReceipt inputReceipt) {

  public ToolResultMetadata {
    if (invocationId != null && invocationId <= 0) {
      throw new IllegalArgumentException("invocationId must be positive");
    }
    if (assistantEntryId != null && assistantEntryId <= 0) {
      throw new IllegalArgumentException("assistantEntryId must be positive");
    }
    assistantEntryId = Objects.requireNonNull(assistantEntryId, "assistantEntryId");
    if (callIndex < 0) {
      throw new IllegalArgumentException("callIndex must not be negative");
    }
    status = Objects.requireNonNull(status, "status");
    if (reason != null) {
      if (invocationId != null) {
        throw new IllegalArgumentException(
            "synthetic tool results must not carry an invocation id");
      }
      if (status != ToolResultStatus.UNKNOWN) {
        throw new IllegalArgumentException(
            "synthetic tool results must be UNKNOWN with HISTORY_CUT reason");
      }
      if (inputReceipt != null) {
        throw new IllegalArgumentException(
            "synthetic tool results must not carry an input receipt");
      }
    } else if (invocationId == null) {
      throw new IllegalArgumentException(
          "real tool results must carry the originating invocation id");
    }
  }

  /** 是否为 history normalization 补写的非真实结果。 */
  public boolean synthetic() {
    return reason == ToolResultReason.HISTORY_CUT;
  }
}
