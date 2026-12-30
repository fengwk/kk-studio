package fun.fengwk.kkstudio.platform.catalog.skill;

/** 技能行。 */
public record StoredSkill(
    Long id, Long repositoryId, String path, String name, String description, Long blobId) {}
