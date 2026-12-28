package fun.fengwk.kkstudio.platform.harness.dto;

import lombok.Data;
import org.jspecify.annotations.Nullable;

/** Thread YOLO 直接控制请求。它只携带目标策略，不携带 Thread version CAS cursor。 */
@Data
public class HarnessThreadYoloUpdateDTO {

  /** 控制目标 ID（canonical UUID string）；省略时只允许修改空闲执行根。 */
  private @Nullable String controlId;

  /** 必填目标 YOLO 策略。 */
  private Boolean yoloEnabled;
}
