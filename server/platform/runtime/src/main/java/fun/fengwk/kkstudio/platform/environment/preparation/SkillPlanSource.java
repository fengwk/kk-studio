package fun.fengwk.kkstudio.platform.environment.preparation;

import java.util.List;
import java.util.UUID;

/** Supplies the skills an Environment may keep, computed from the current catalog and access. */
public interface SkillPlanSource {

  /** The complete set of skills allowed on the Environment; every other installation is deleted. */
  List<Asset> allowed(UUID environmentId);

  /** One skill and its stored ZIP package. */
  record Asset(UUID id, String name, UUID blobId, String sha256, long size) {}
}
