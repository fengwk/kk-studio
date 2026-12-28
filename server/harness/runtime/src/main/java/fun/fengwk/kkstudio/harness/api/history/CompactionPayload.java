package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;

/**
 * SUMMARY 压缩协调成功的 durable 摘要结果 payload（NATIVE 模式记录 NativeCompactionPayload，不写本类型）。
 *
 * <p>{@code summaryText} 必须非空；mode / trigger / cut 从外层 COMPACTION_START 的 {@link
 * CompactionStart} 读取。一次摘要压缩 complete 当且仅当 mode 为
 * SUMMARY、存在本结果且 COMPACTION_END outcome 为 COMPLETED；trigger 决定是否机械续作 owner model。
 *
 * <p>{@code assistantMetadata} 是这次压缩模型调用的原始 provider 元数据（stopReason / usage /
 * decodeDuration）：只有正式模型输出才携带，纯摘要组装显式传 null。null 表示没有真实模型用量事实，读取侧绝不据此伪造 0 用量；cost / pricing /
 * replay hash 不属于这里。
 */
public record CompactionPayload(String summaryText, AssistantMessageMetadata assistantMetadata)
    implements EntryPayload {

  public CompactionPayload {
    if (summaryText == null || summaryText.isBlank()) {
      throw new IllegalArgumentException("summaryText must not be blank");
    }
  }

  @Override
  public EntryType type() {
    return EntryType.COMPACTION;
  }
}
