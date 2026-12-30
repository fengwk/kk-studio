package fun.fengwk.kkstudio.platform.environment.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;
import org.jspecify.annotations.Nullable;

import java.util.Map;

/** Internal runtime projection, never an HTTP input. */
@Data
@EqualsAndHashCode(callSuper = true)
public class DaemonConfigDTO extends EnvironmentDefinitionDTO {
  private @Nullable Map<String, DaemonMcpServerConfiguration> mcpServers;
  @JsonIgnore @ToString.Exclude private Map<String, String> environmentVariables = Map.of();
  @JsonIgnore @ToString.Exclude private Map<String, String> skillVariables = Map.of();
}
