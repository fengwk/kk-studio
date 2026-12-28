package fun.fengwk.kkstudio.platform.harness.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import org.jspecify.annotations.Nullable;

/** 手动压缩提交结果。 */
@Data
public class HarnessThreadCompactResultDTO {

  /** 提交后的权威 Thread projection。 */
  private HarnessThreadDTO thread;

  /** Control target of the accepted compaction. */
  private String controlId;

  /** 本次压缩 Turn 的 start Entry。 */
  private String turnStartEntryId;

  /** Created summary child Thread; native compaction has no child. */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String childThreadId;
}
