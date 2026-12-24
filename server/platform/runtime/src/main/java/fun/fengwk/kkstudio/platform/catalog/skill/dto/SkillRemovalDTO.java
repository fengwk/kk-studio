package fun.fengwk.kkstudio.platform.catalog.skill.dto;

import java.util.List;
import java.util.UUID;

/** 待确认删除的技能与当前引用它的 Agent。 */
public record SkillRemovalDTO(UUID skillId, String name, List<SkillAgentDTO> agents) {}
