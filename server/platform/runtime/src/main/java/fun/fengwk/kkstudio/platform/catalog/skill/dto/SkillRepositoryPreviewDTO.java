package fun.fengwk.kkstudio.platform.catalog.skill.dto;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;

/**
 * 一次上游读取的结果；保存时回传 {@code commitId} 与 {@code version}。
 *
 * @param repositoryId 已有仓库的 ID；新仓库为空
 * @param version 已有仓库的当前版本；新仓库为空
 * @param skills 上游技能在前，随后是上游已移除的技能，各自按路径排序
 */
public record SkillRepositoryPreviewDTO(
    @Nullable UUID repositoryId,
    String repository,
    String branch,
    String commitId,
    @Nullable Long version,
    List<SkillPreviewDTO> skills) {}
