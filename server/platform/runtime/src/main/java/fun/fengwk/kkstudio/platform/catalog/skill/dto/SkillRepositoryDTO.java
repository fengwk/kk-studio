package fun.fengwk.kkstudio.platform.catalog.skill.dto;

import fun.fengwk.kkstudio.platform.secret.SecretConfiguredDTO;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 技能仓库及其已选技能；技能按路径排序。 */
public record SkillRepositoryDTO(
    UUID id,
    String repository,
    String branch,
    SecretConfiguredDTO accessToken,
    String commitId,
    Long version,
    List<SkillDTO> skills,
    Instant createdAt,
    Instant updatedAt) {}
