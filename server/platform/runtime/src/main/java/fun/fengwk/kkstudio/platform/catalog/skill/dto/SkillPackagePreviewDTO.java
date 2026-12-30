package fun.fengwk.kkstudio.platform.catalog.skill.dto;

import org.jspecify.annotations.Nullable;

import java.util.List;

public record SkillPackagePreviewDTO(
    String repository,
    String branch,
    String commitId,
    @Nullable Long version,
    List<String> includePatterns,
    List<SkillPreviewDTO> skills) {}
