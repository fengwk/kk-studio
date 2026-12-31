package fun.fengwk.kkstudio.studio;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentSharedProjection;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;
import fun.fengwk.kkstudio.studio.dto.SpaceAgentDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceEnvironmentDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceMemberDTO;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Reads membership, sharing and the corresponding platform data in the same snapshot. */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class SpaceResourceProjection {
  private final SpaceService spaces;
  private final WorkbenchAssets assets;
  private final SpaceDirectoryInputs directoryInputs;
  private final EnvironmentService environmentService;
  private final AgentService agentService;

  public SpaceResourceProjection(
      SpaceService spaces,
      WorkbenchAssets assets,
      SpaceDirectoryInputs directoryInputs,
      EnvironmentService environmentService,
      AgentService agentService) {
    this.spaces = spaces;
    this.assets = assets;
    this.directoryInputs = directoryInputs;
    this.environmentService = environmentService;
    this.agentService = agentService;
  }

  public List<SpaceMemberDTO> members(Long actor, Long spaceId) {
    var members = spaces.members(actor, spaceId);
    Map<Long, String> usernames =
        directoryInputs
            .usersByIds(members.stream().map(SpaceService.Member::userId).toList())
            .stream()
            .collect(
                Collectors.toMap(
                    SpaceDirectoryInputs.User::id, SpaceDirectoryInputs.User::username));
    return members.stream()
        .map(member -> new SpaceMemberDTO(member.userId(), usernames.get(member.userId())))
        .toList();
  }

  public List<SpaceDirectoryInputs.User> userDirectory(Long actor, Long spaceId) {
    spaces.requireMember(actor, spaceId);
    return directoryInputs.enabledUsers();
  }

  public List<SpaceEnvironmentDTO> environments(Long actor, Long spaceId) {
    spaces.requireMember(actor, spaceId);
    return environments(actor);
  }

  public List<SpaceEnvironmentDTO> environments(Long actor) {
    return assets.environments(actor).stream()
        .map(
            environment -> {
              var summary =
                  environmentService.connectionSummary(EnvironmentId.of(environment.id()));
              var status = summary.status();
              return new SpaceEnvironmentDTO(
                  environment.id(),
                  environment.name(),
                  environment.ownerId(),
                  status.status(),
                  status.statusExpiresAt(),
                  summary.capabilities());
            })
        .toList();
  }

  public List<SpaceAgentDTO> agents(Long actor, Long spaceId) {
    spaces.requireMember(actor, spaceId);
    return agents(actor);
  }

  public List<SpaceAgentDTO> agents(Long actor) {
    Set<Long> environments =
        assets.environments(actor).stream()
            .map(SpaceDirectoryInputs.Environment::id)
            .collect(Collectors.toSet());
    return agentService.sharedProjections(assets.agents(actor)).stream()
        .filter(
            agent -> agent.environmentId() == null || environments.contains(agent.environmentId()))
        .map(
            agent -> {
              var cli = assets.cli(new AgentSharedProjection.Key(agent.ownerId(), agent.id()));
              return new SpaceAgentDTO(
                  agent.id(),
                  agent.ownerId(),
                  cli.available(),
                  cli.limit(),
                  agent.name(),
                  agent.description(),
                  agent.driver(),
                  agent.runtime(),
                  agent.environmentId(),
                  agent.environmentName(),
                  agent.environmentReady());
            })
        .toList();
  }
}
