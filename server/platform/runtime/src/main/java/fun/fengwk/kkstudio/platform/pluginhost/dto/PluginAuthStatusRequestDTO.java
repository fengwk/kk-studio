package fun.fengwk.kkstudio.platform.pluginhost.dto;

import lombok.Data;
import lombok.ToString;

/** Status lookup is a POST so the management handle does not enter a URL. */
@Data
public class PluginAuthStatusRequestDTO {

  @ToString.Exclude private String authAttemptId;
}
