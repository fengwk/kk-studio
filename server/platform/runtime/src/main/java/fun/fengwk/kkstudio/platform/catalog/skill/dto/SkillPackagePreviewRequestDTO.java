package fun.fengwk.kkstudio.platform.catalog.skill.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.util.List;

public record SkillPackagePreviewRequestDTO(
    @Nullable Long packageId,
    @Nullable String repository,
    @Nullable String branch,
    @Nullable SecretUpdate accessToken,
    @Nullable List<String> includePatterns) {}
