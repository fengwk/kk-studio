package fun.fengwk.kkstudio.platform.environment.dto;

import lombok.Data;
import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.util.List;
import java.util.Map;

/** 更新 Environment 的备注和 Daemon 配置。 */
@Data
public class EnvironmentUpdateDTO {
  private Long expectedVersion;
  private @Nullable String note;
  private boolean relayOnly;
  private EnvironmentDefinitionDTO daemonConfig;
  private List<String> mcpServerIds = List.of();
  private List<String> skillPackageIds = List.of();
  private @Nullable Map<String, SecretUpdate> variables;
}
