package fun.fengwk.kkstudio.platform.catalog.dto;

import lombok.Data;

/** Version required to restore an archived Agent. */
@Data
public class AgentRestoreRequestDTO {
  private Long version;
}
