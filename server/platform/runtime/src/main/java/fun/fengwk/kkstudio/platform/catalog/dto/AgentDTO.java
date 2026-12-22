package fun.fengwk.kkstudio.platform.catalog.dto;

import lombok.Data;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Public Agent projection. Provider credentials are never included. */
@Data
public class AgentDTO {
  private UUID id;
  private String name;
  private @Nullable String description;
  private String driver;
  private @Nullable UUID environmentId;
  private @Nullable String environmentName;
  private @Nullable Boolean environmentReady;

  /** 暂恒为 null；由本地投影的 AssistantMessageMetadata.nativeStep.model 填充。 */
  private @Nullable String lastModel;

  private @Nullable String systemPrompt;
  private @Nullable UUID defaultModelId;
  private @Nullable String variant;
  private List<String> tools = List.of();
  private List<String> skills = List.of();
  private List<UUID> subagentIds = List.of();
  private @Nullable String runtime;
  private @Nullable String model;
  private @Nullable String effort;
  private @Nullable String nativeAgent;
  private List<String> launchArgs = List.of();
  private int sharedSpaceCount;
  private Long version;
  private Instant createdAt;
  private Instant updatedAt;
}
