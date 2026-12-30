package fun.fengwk.kkstudio.platform.catalog.skill.dto;

import java.util.List;

/** 用户确认删除的技能，以及确认时看到的全部引用 Agent；没有引用时为空数组。 */
public record SkillRemovalConfirmationDTO(Long skillId, List<Long> agentIds) {}
