package fun.fengwk.kkstudio.platform.environment.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.annotation.OptBoolean;
import lombok.Data;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;

/** 一张 Environment 卡片持久化并由 Daemon 热应用的完整配置；所有外部输入通过 {@link DaemonConfigCodec} 校验。 */
@Data
public class DaemonConfigDTO {
  public static final List<String> DEFAULT_BUILTIN_AGENTS_MD_PATHS = List.of("~/.agents/AGENTS.md");

  private @Nullable String bashExecutable;
  private @Nullable DaemonLspConfiguration lsp;
  private @Nullable String proxyUrl;
  private @Nullable Map<String, DaemonMcpServerConfiguration> mcpServers;

  @JsonProperty(isRequired = OptBoolean.FALSE)
  @JsonSetter(nulls = Nulls.FAIL)
  private List<String> builtinAgentsMdPaths = DEFAULT_BUILTIN_AGENTS_MD_PATHS;

  private @Nullable DaemonLocalAgentConfiguration localAgent;
}
