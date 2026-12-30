package fun.fengwk.kkstudio.platform.catalog.skill.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.util.List;
import java.util.Map;

public record SkillPackageSaveRequestDTO(
    @Nullable Long packageId,
    @Nullable String repository,
    @Nullable String branch,
    @Nullable SecretUpdate accessToken,
    @Nullable List<String> includePatterns,
    String name,
    @Nullable String description,
    String commitId,
    @Nullable Long expectedVersion,
    @Nullable Map<String, SecretUpdate> env) {}
