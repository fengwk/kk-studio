package fun.fengwk.kkstudio.platform.environment.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.OptBoolean;
import lombok.Data;
import lombok.ToString;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** MCP process or HTTP endpoint configuration; environment variables and headers are secrets. */
@Data
public class DaemonMcpServerConfiguration {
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

  /** Persisted internally; public request binding must use mcpSecretPatch instead. */
  @ToString.Exclude @JsonIgnore private @Nullable Map<String, String> env;

  /** Persisted internally; public request binding must use mcpSecretPatch instead. */
  @ToString.Exclude @JsonIgnore private @Nullable Map<String, String> headers;

  /** Owner projection, recomputed by the codec; never used to apply configuration. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private @Nullable Map<String, Boolean> secretConfigured;
}
