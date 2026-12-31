package fun.fengwk.kkstudio.platform.catalog.definition;

import lombok.Builder;
import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** User-owned Agent row with common facts, driver configuration and subagent edges. */
@Builder(toBuilder = true)
public record Agent(
    Long id,
    Long ownerUserId,
    String name,
    String description,
    AgentConfig config,
    List<String> cliPermissions,
    List<Long> subagentIds,
    @Nullable Instant deletedAt,
    Long version,
    Instant createdAt,
    Instant updatedAt) {

  public Agent {
    Objects.requireNonNull(config, "config");
    cliPermissions = permissions(cliPermissions == null ? List.of("READ") : cliPermissions);
    subagentIds = subagentIds == null ? List.of() : List.copyOf(subagentIds);
  }

  private static final Set<String> ALLOWED =
      Set.of(
          "READ",
          "COLLABORATE",
          "ORGANIZE",
          "MANAGE_AGENT",
          "MANAGE_SCHEDULE",
          "MANAGE_RESOURCE",
          "SHARE",
          "DELETE");

  static boolean validCliPermissions(List<String> values) {
    return values != null
        && values.size() <= ALLOWED.size()
        && values.stream().allMatch(value -> value != null && ALLOWED.contains(value))
        && new HashSet<>(values).size() == values.size();
  }

  static List<String> permissions(List<String> values) {
    if (!validCliPermissions(values)) {
      throw DomainException.validation(
          "agent", "cliPermissions must contain distinct supported permissions");
    }
    return List.copyOf(values);
  }

  public String driver() {
    return config.driver();
  }

  public boolean deleted() {
    return deletedAt != null;
  }
}
