package fun.fengwk.kkstudio.platform.harness.dto;

import lombok.Data;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;

/** 从已记录模型输出的父链读取的请求结构摘要，不是 Provider 协议请求体。 */
@Data
public class HarnessProviderRequestPreviewDTO {

  /** 输出记录的创建时间。 */
  private Instant recordedAt;

  /** 输出记录包含的模型名（如有）。 */
  private @Nullable String modelName;

  /** 被查看模型输出的请求前缀 head Entry id（canonical UUID 文本）。 */
  private String sourceHeadEntryId;

  /** 请求前缀的有序消息结构。 */
  private List<HarnessRequestSummaryMessageDTO> messages;
}
