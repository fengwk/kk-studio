package fun.fengwk.kkstudio.platform.catalog.skill.dto;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.util.List;
import java.util.UUID;

/**
 * 保存预览结果：前四个字段与预览请求相同，全部已选技能一起更新到 {@code commitId}。
 *
 * @param commitId 预览返回的提交；{@code selectedPaths} 为空时可省略
 * @param expectedVersion 已有仓库必填，取自预览或列表
 * @param selectedPaths 保存后保留的全部技能路径；已有仓库传空数组表示删除整个仓库，不访问上游
 * @param confirmedRemovals 本次会删除的全部技能及其引用 Agent；为空等同于空数组
 */
public record SkillRepositorySaveRequestDTO(
    @Nullable UUID repositoryId,
    @Nullable String repository,
    @Nullable String branch,
    @Nullable SecretUpdate accessToken,
    @Nullable String commitId,
    @Nullable Long expectedVersion,
    List<String> selectedPaths,
    @Nullable List<SkillRemovalConfirmationDTO> confirmedRemovals) {}
