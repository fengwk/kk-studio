package fun.fengwk.kkstudio.platform.environment.dto;

import java.util.List;

/** {@code POST /api/platform/environments/{environmentId}/skills} 的结果。 */
public record EnvironmentSkillsResultDTO(List<EnvironmentSkillDTO> items) {
  public EnvironmentSkillsResultDTO {
    if (items == null) {
      throw new IllegalArgumentException("items is required");
    }
    items = List.copyOf(items);
  }
}
