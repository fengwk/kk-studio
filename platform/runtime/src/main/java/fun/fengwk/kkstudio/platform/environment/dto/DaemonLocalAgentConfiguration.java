package fun.fengwk.kkstudio.platform.environment.dto;

import lombok.Data;

/** LocalAgent execution limits for one Environment. */
@Data
public class DaemonLocalAgentConfiguration {
  private Integer maxConcurrentSessions = 4;
}
