package fun.fengwk.kkstudio.web.environment;

import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentSkillSync.Installed;

/** Installed metadata only, never the skill package or its source credentials. */
public record InstalledSkillDTO(Long id, String name, String sha256) {
  static InstalledSkillDTO of(Installed item) {
    return new InstalledSkillDTO(item.id(), item.name(), item.sha256());
  }
}
