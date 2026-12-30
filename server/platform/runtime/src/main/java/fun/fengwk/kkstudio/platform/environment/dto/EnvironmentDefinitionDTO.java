package fun.fengwk.kkstudio.platform.environment.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.annotation.OptBoolean;
import lombok.Data;
import org.jspecify.annotations.Nullable;

import java.util.List;

@Data
public class EnvironmentDefinitionDTO {
  public static final List<String> DEFAULT_BUILTIN_AGENTS_MD_PATHS = List.of("~/.agents/AGENTS.md");

  private @Nullable String bashExecutable;
  private @Nullable String proxyUrl;

  @JsonProperty(isRequired = OptBoolean.FALSE)
  @JsonSetter(nulls = Nulls.FAIL)
  private List<String> builtinAgentsMdPaths = DEFAULT_BUILTIN_AGENTS_MD_PATHS;

  private @Nullable DaemonLocalAgentConfiguration localAgent;
}
