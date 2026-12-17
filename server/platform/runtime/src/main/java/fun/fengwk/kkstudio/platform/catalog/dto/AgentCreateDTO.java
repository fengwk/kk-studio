package fun.fengwk.kkstudio.platform.catalog.dto;

import lombok.Data;
import lombok.EqualsAndHashCode;

/** {@code POST /api/platform/agents} 的请求体。 */
@Data
@EqualsAndHashCode(callSuper = true)
public class AgentCreateDTO extends AgentEditablePropertiesDTO {
  private String name;
}
