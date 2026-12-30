package fun.fengwk.kkstudio.platform.environment.preparation;

import java.util.List;

/** Supplies the complete installation plan in Environment selection order. */
public interface SkillPlanSource {

  /** Install every selected package and remove unselected installations. */
  List<Asset> allowed(Long environmentId);

  /** One package and its whole ZIP, regardless of the number of skills inside. */
  record Asset(Long id, String name, Long blobId, String sha256, long size) {}
}
