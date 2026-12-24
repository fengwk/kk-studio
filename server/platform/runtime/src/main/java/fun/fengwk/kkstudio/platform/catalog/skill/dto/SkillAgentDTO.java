package fun.fengwk.kkstudio.platform.catalog.skill.dto;

import java.util.UUID;

/** 正在使用某个技能的 Agent。 */
public record SkillAgentDTO(UUID id, String name) {}
