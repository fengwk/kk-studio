package fun.fengwk.kkstudio.platform.environment.dto;

import lombok.Data;
import org.jspecify.annotations.Nullable;

import java.util.Map;

/** 更新 Environment 的备注和 Daemon 配置。 */
@Data
public class EnvironmentUpdateDTO {
  private Long expectedVersion;
  private @Nullable String note;
  private boolean relayOnly;
  private DaemonConfigDTO daemonConfig;
  private @Nullable Map<String, McpSecretUpdateDTO> mcpSecretPatch;
}
