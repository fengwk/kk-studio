package fun.fengwk.kkstudio.platform.catalog.skill.dto;

import java.util.List;

/** 待确认删除的技能与当前引用它的 Agent。 */
public record SkillRemovalDTO(Long skillId, String name, List<SkillAgentDTO> agents) {}
