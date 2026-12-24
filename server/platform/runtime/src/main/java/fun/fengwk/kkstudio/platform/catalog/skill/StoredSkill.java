package fun.fengwk.kkstudio.platform.catalog.skill;

import java.util.UUID;

/** 技能行。 */
public record StoredSkill(
    UUID id, UUID repositoryId, String path, String name, String description, UUID blobId) {}
