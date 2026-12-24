package fun.fengwk.kkstudio.platform.catalog.definition;

import lombok.Builder;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** User-owned Agent row and normalized catalog configuration. */
@Builder(toBuilder = true)
public record Agent(
    UUID id,
    UUID ownerUserId,
    String name,
    String description,
    String driver,
    UUID environmentId,
    UUID defaultModelId,
    String systemPrompt,
    String variant,
    List<String> tools,
    List<UUID> skillIds,
    List<String> skillNames,
    boolean useProjectSkills,
    List<UUID> subagentIds,
    List<String> subagentNames,
    String runtime,
    String model,
    String effort,
    String nativeAgent,
    List<String> launchArgs,
    String configJson,
    Instant deletedAt,
    Long version,
    Instant createdAt,
    Instant updatedAt) {

  public Agent {
    tools = tools == null ? List.of() : List.copyOf(tools);
    skillIds = skillIds == null ? List.of() : List.copyOf(skillIds);
    skillNames = skillNames == null ? List.of() : List.copyOf(skillNames);
    subagentIds = subagentIds == null ? List.of() : List.copyOf(subagentIds);
    subagentNames = subagentNames == null ? List.of() : List.copyOf(subagentNames);
    launchArgs = launchArgs == null ? List.of() : List.copyOf(launchArgs);
  }

  public boolean deleted() {
    return deletedAt != null;
  }
}
