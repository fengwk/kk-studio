package fun.fengwk.kkstudio.platform.catalog.dto;

import lombok.Data;
import org.jspecify.annotations.Nullable;

import java.util.List;

/** Catalog Agent fields shared by create and update requests. */
@Data
public class AgentEditablePropertiesDTO {
  private @Nullable String description;
  private String driver;
  private @Nullable Long environmentId;
  private @Nullable String systemPrompt;
  private @Nullable Long defaultModelId;
  private @Nullable String variant;
  private List<String> tools = List.of();
  private List<Long> skillIds = List.of();
  private boolean useProjectSkills;
  private boolean allowDelegation;
  private List<Long> subagentIds = List.of();
  private @Nullable String runtime;
  private @Nullable String model;
  private @Nullable String effort;
  private @Nullable String nativeAgent;
  private List<String> launchArgs = List.of();
}
