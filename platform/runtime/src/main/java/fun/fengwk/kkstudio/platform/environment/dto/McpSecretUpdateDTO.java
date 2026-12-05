package fun.fengwk.kkstudio.platform.environment.dto;

import lombok.Data;
import lombok.ToString;
import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.util.Map;

/** MCP secret patch using the shared KEEP/SET/CLEAR contract. */
@Data
public class McpSecretUpdateDTO {
  @ToString.Exclude private @Nullable Map<String, SecretUpdate> env;
  @ToString.Exclude private @Nullable Map<String, SecretUpdate> headers;
}
