package fun.fengwk.kkstudio.platform.catalog.skill.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.util.UUID;

/**
 * 预览新仓库，或为已有仓库检查更新。
 *
 * @param repositoryId 已有仓库的 ID；为空表示新仓库
 * @param repository 新仓库必填；已有仓库可省略，否则必须与已保存地址一致
 * @param branch 为空时，新仓库使用远端默认分支，已有仓库使用已保存分支
 * @param accessToken 为空时，新仓库匿名访问，已有仓库保留现有令牌；新仓库只接受 SET
 */
public record SkillRepositoryPreviewRequestDTO(
    @Nullable UUID repositoryId,
    @Nullable String repository,
    @Nullable String branch,
    @Nullable SecretUpdate accessToken) {}
