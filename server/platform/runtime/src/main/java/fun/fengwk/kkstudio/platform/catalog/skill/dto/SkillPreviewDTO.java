package fun.fengwk.kkstudio.platform.catalog.skill.dto;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;

/**
 * 预览中的一个技能。
 *
 * @param skillId 技能库中的 ID；{@link SkillChange#AVAILABLE} 时为空
 * @param agents 正在使用它的 Agent；取消选择或上游移除时会从这些 Agent 中去掉
 */
public record SkillPreviewDTO(
    @Nullable UUID skillId,
    String path,
    String name,
    String description,
    SkillChange change,
    List<SkillAgentDTO> agents) {}
