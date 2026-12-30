package fun.fengwk.kkstudio.platform.environment.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.OptBoolean;
import lombok.Data;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

@Data
public class McpServerConfigDTO {
  @JsonProperty(isRequired = OptBoolean.FALSE)
  private boolean enabled = true;

  private @Nullable String description;
  private @Nullable Integer timeoutSeconds;
  private @Nullable String cwd;

  @JsonProperty(isRequired = OptBoolean.FALSE)
  private List<String> includeTools = new ArrayList<>();

  @JsonProperty(isRequired = OptBoolean.FALSE)
  private List<String> excludeTools = new ArrayList<>();

  private String type;
  private @Nullable String command;
  private @Nullable List<String> args;
  private @Nullable String url;
}
