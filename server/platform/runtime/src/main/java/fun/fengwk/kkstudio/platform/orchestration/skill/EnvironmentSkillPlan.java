package fun.fengwk.kkstudio.platform.orchestration.skill;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery.SelectedSkill;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.preparation.SkillPlanSource;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;

import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

/**
 * Read one consistent set of eligible packages only after the Daemon has acquired its sync lock.
 */
@Component
@RequiredArgsConstructor
public class EnvironmentSkillPlan implements SkillPlanSource {
  private final AgentAccessQuery agents;
  private final StorageBlobRepository blobs;
  private final SpaceRelations spaces;
  private final EnvironmentAccessQuery environments;

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<Asset> allowed(UUID environmentId) {
    var environment =
        environments
            .find(environmentId)
            .filter(row -> !row.deleted() && row.ownerEnabled())
            .orElseThrow(() -> DomainException.notFound("environment"));
    var owners = new HashSet<>(spaces.environmentMembers(environmentId));
    owners.add(environment.ownerUserId());
    var selected = new LinkedHashMap<UUID, SelectedSkill>();
    agents.selectedSkills(owners).forEach(skill -> selected.putIfAbsent(skill.id(), skill));
    agents
        .sharedAgentSkills(spaces.sharedAgentIds(environment.ownerUserId()))
        .forEach(skill -> selected.putIfAbsent(skill.id(), skill));
    var packages =
        blobs.getByIds(selected.values().stream().map(SelectedSkill::blobId).distinct().toList());
    return selected.values().stream()
        .sorted(Comparator.comparing(SelectedSkill::id, UuidOrder.COMPARATOR))
        .map(
            skill -> {
              var blob = packages.get(skill.blobId());
              return new Asset(
                  skill.id(), skill.name(), skill.blobId(), blob.getSha256(), blob.getSizeBytes());
            })
        .toList();
  }
}
