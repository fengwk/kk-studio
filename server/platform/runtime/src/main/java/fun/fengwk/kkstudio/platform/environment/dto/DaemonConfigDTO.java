package fun.fengwk.kkstudio.platform.environment.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.annotation.OptBoolean;
import lombok.Data;
import lombok.ToString;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;

/** Environment 卡片完整配置的结构；完整存储值编解码与校验由 {@code environment.config.DaemonConfigCodec} 负责。 */
@Data
public class DaemonConfigDTO {
  public static final List<String> DEFAULT_BUILTIN_AGENTS_MD_PATHS = List.of("~/.agents/AGENTS.md");

  // Resolved for delivery only; never include package secrets in management views.
  @JsonIgnore @ToString.Exclude private Map<String, String> environmentVariables = Map.of();
  @JsonIgnore @ToString.Exclude private Map<String, String> skillVariables = Map.of();

  private @Nullable String bashExecutable;
  private @Nullable String proxyUrl;
  private @Nullable Map<String, DaemonMcpServerConfiguration> mcpServers;

  @JsonProperty(isRequired = OptBoolean.FALSE)
  @JsonSetter(nulls = Nulls.FAIL)
  private List<String> builtinAgentsMdPaths = DEFAULT_BUILTIN_AGENTS_MD_PATHS;

  private @Nullable DaemonLocalAgentConfiguration localAgent;
}
