package fun.fengwk.kkstudio.platform.environment.dto;

import org.jspecify.annotations.Nullable;

/** 一项技能在 Environment 卡片上的管理结果。 */
public record EnvironmentSkillDTO(
    String name,
    @Nullable String description,
    @Nullable String repository,
    @Nullable String ref,
    @Nullable String path,
    @Nullable String commit,
    @Nullable String contentHash,
    @Nullable String targetCommit,
    String status) {
  public EnvironmentSkillDTO {
    if (name == null || name.isBlank() || status == null || status.isBlank()) {
      throw new IllegalArgumentException("Invalid skill result item");
    }
  }
}
