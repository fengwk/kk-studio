package fun.fengwk.kkstudio.platform.catalog.skill.dto;

import fun.fengwk.kkstudio.platform.secret.SecretConfiguredDTO;

import java.time.Instant;
import java.util.List;

public record SkillPackageDTO(
    Long id,
    String name,
    String description,
    String repository,
    String branch,
    String commitId,
    SecretConfiguredDTO accessToken,
    List<String> includePatterns,
    List<String> envKeys,
    Long version,
    Instant createdAt,
    Instant updatedAt) {}
