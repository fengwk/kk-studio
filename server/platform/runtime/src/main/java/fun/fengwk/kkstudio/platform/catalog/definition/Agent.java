package fun.fengwk.kkstudio.platform.catalog.definition;

import lombok.Builder;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** User-owned Agent row with common facts, driver configuration and delegation/skill edges. */
@Builder(toBuilder = true)
public record Agent(
    Long id,
    Long ownerUserId,
    String name,
    String description,
    AgentConfig config,
    List<Long> skillIds,
    List<String> skillNames,
    boolean useProjectSkills,
    boolean allowDelegation,
    List<Long> subagentIds,
    @Nullable Instant deletedAt,
    Long version,
    Instant createdAt,
    Instant updatedAt) {

  public Agent {
    Objects.requireNonNull(config, "config");
    skillIds = skillIds == null ? List.of() : List.copyOf(skillIds);
    skillNames = skillNames == null ? List.of() : List.copyOf(skillNames);
    subagentIds = subagentIds == null ? List.of() : List.copyOf(subagentIds);
  }

  public String driver() {
    return config.driver();
  }

  public boolean deleted() {
    return deletedAt != null;
  }
}
