package fun.fengwk.kkstudio.platform.environment.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import lombok.ToString;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;

/** MCP process or HTTP endpoint configuration; environment variables and headers are secrets. */
@Data
public class DaemonMcpServerConfiguration {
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
