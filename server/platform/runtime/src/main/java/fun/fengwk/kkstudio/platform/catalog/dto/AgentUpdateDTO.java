package fun.fengwk.kkstudio.platform.catalog.dto;

import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * PUT body contains editable Agent fields and {@link #expectedVersion}; immutable name is supplied
 * by the route.
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class AgentUpdateDTO extends AgentEditablePropertiesDTO {

  /** 必填非负版本号；必须与当前 Agent 版本一致。 */
  private Long expectedVersion;
}
