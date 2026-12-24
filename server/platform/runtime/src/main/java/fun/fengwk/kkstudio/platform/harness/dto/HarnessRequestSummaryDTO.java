package fun.fengwk.kkstudio.platform.harness.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import org.jspecify.annotations.Nullable;

import java.util.List;

/** 当前查看者拥有的进行中请求的结构摘要。 */
@Data
public class HarnessRequestSummaryDTO {

  /** 请求前缀的有序消息结构；当前没有查看者拥有的进行中请求时为 null（required-nullable）。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable List<HarnessRequestSummaryMessageDTO> messages;
}
