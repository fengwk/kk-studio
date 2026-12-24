package fun.fengwk.kkstudio.platform.catalog.skill;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.UUID;

/** 技能仓库行；访问令牌不进入日志。 */
public record StoredSkillRepository(
    UUID id,
    String repository,
    String branch,
    @Nullable String accessToken,
    String commitId,
    long version,
    Instant createdAt,
    Instant updatedAt) {

  @Override
  public String toString() {
    return "StoredSkillRepository[id=" + id + ", version=" + version + "]";
  }
}
