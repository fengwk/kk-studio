package fun.fengwk.kkstudio.web.environment;

import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;

import java.util.UUID;

/** Installed metadata only, never the skill package or its source credentials. */
public record InstalledSkillDTO(UUID id, String name, String sha256) {
  static InstalledSkillDTO of(SkillRelay.Installed item) {
    return new InstalledSkillDTO(item.id(), item.name(), item.sha256());
  }
}
