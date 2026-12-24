package fun.fengwk.kkstudio.platform.catalog.skill.dto;

import java.util.UUID;

/** 技能库中的一个技能；{@code path} 为仓库内目录，{@code .} 表示仓库根目录。 */
public record SkillDTO(UUID id, String path, String name, String description) {}
