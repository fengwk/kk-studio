package fun.fengwk.kkstudio.platform.orchestration.skill;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository.SelectedPackage;
import fun.fengwk.kkstudio.platform.environment.preparation.SkillPlanSource;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;

import java.util.List;

/**
 * Read one consistent set of eligible packages only after the Daemon has acquired its sync lock.
 */
@Component
@RequiredArgsConstructor
public class EnvironmentSkillPlan implements SkillPlanSource {
  private final EnvironmentRepository repository;
  private final StorageBlobRepository blobs;
  private final EnvironmentAccessQuery environments;

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<Asset> allowed(Long environmentId) {
    var environment =
        environments
            .find(environmentId)
            .filter(row -> !row.deleted() && row.ownerEnabled())
            .orElseThrow(() -> DomainException.notFound("environment"));
    var selected = repository.selectedPackages(environmentId, environment.ownerUserId());
    var packages =
        blobs.getByIds(selected.stream().map(SelectedPackage::blobId).distinct().toList());
    return selected.stream()
        .map(
            skill -> {
              var blob = packages.get(skill.blobId());
              return new Asset(
                  skill.id(), skill.name(), skill.blobId(), blob.getSha256(), blob.getSizeBytes());
            })
        .toList();
  }
}
