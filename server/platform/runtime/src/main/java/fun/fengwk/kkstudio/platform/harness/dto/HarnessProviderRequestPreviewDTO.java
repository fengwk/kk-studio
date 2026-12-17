package fun.fengwk.kkstudio.platform.harness.dto;

import lombok.Data;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/** 从已记录模型输出的父链读取的请求结构摘要，不是 Provider 协议请求体。 */
@Data
public class HarnessProviderRequestPreviewDTO {

  /** 摘要的固定提示。 */
  public static final String HISTORICAL_NOTICE =
      "This summary describes the recorded history before this output. It is not the Provider request.";

  /** 视图判别符，恒为 {@link Kind#HISTORICAL_REQUEST_PREVIEW}。 */
  private Kind kind;

  /** 预览生成时间。 */
  private Instant generatedAt;

  /** Provider 协议类型不从账本推断。 */
  private @Nullable String providerType;

  /** 输出记录包含的模型名（如有）。 */
  private @Nullable String modelName;

  /** 摘要 JSON 的 UTF-8 字节数。 */
  private int bodyByteSize;

  /** 仅含历史结构的摘要 JSON。 */
  private String bodyJson;

  /** 被查看模型输出的请求前缀 head Entry id（canonical UUID 文本）。 */
  private @Nullable String sourceHeadEntryId;

  /** 固定提示，恒为 {@link #HISTORICAL_NOTICE}。 */
  private String notice;

  /** 历史 Provider 请求视图判别符。 */
  public enum Kind {
    HISTORICAL_REQUEST_PREVIEW
  }
}
