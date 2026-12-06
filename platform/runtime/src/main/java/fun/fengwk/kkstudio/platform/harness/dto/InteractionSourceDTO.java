package fun.fengwk.kkstudio.platform.harness.dto;

import lombok.Data;
import org.jspecify.annotations.Nullable;

/** 服务端解析的待办来源。 */
@Data
public class InteractionSourceDTO {

  /** 来源类型，固定为 {@code CHAT_SPACE}。 */
  private String kind;

  /** 待办所在 ChatSpace 的 ID。 */
  private String id;

  private @Nullable String title;

  /** ChatSpace 页面链接：{@code /spaces/<spaceId>}。 */
  private @Nullable String link;
}
