package fun.fengwk.kkstudio.studio;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentSharedProjection;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceAgentDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceEnvironmentDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceMemberDTO;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Reads membership, sharing and the corresponding platform data in the same snapshot. */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ChatSpaceResourceProjection {
  private final ChatSpaceService spaces;
  private final ChatSpaceShares shares;
  private final SpaceDirectoryInputs directoryInputs;
  private final EnvironmentService environmentService;
  private final AgentService agentService;

  public ChatSpaceResourceProjection(
      ChatSpaceService spaces,
      ChatSpaceShares shares,
      SpaceDirectoryInputs directoryInputs,
      EnvironmentService environmentService,
      AgentService agentService) {
    this.spaces = spaces;
    this.shares = shares;
    this.directoryInputs = directoryInputs;
    this.environmentService = environmentService;
    this.agentService = agentService;
  }

  public List<ChatSpaceMemberDTO> members(Long actor, Long spaceId) {
    var members = spaces.members(actor, spaceId);
    Map<Long, String> usernames =
        directoryInputs
            .usersByIds(members.stream().map(ChatSpaceService.Member::userId).toList())
            .stream()
            .collect(
                Collectors.toMap(
                    SpaceDirectoryInputs.User::id, SpaceDirectoryInputs.User::username));
    return members.stream()
        .map(member -> new ChatSpaceMemberDTO(member.userId(), usernames.get(member.userId())))
        .toList();
  }

  public List<SpaceDirectoryInputs.User> userDirectory(Long actor, Long spaceId) {
    spaces.requireMember(actor, spaceId);
    return directoryInputs.enabledUsers();
  }

  public List<ChatSpaceEnvironmentDTO> environments(Long actor, Long spaceId) {
    spaces.requireMember(actor, spaceId);
    return environments(actor);
  }

  public List<ChatSpaceEnvironmentDTO> environments(Long actor) {
    return shares.environments(actor).stream()
        .map(
            environment -> {
              var summary =
                  environmentService.connectionSummary(EnvironmentId.of(environment.id()));
              var status = summary.status();
              return new ChatSpaceEnvironmentDTO(
                  environment.id(),
                  environment.name(),
                  environment.ownerId(),
                  status.status(),
                  status.statusExpiresAt(),
                  summary.capabilities());
            })
        .toList();
  }

  public List<ChatSpaceAgentDTO> agents(Long actor, Long spaceId) {
    spaces.requireMember(actor, spaceId);
    return agents(actor);
  }

  public List<ChatSpaceAgentDTO> agents(Long actor) {
    Set<Long> environments =
        shares.environments(actor).stream()
            .map(SpaceDirectoryInputs.Environment::id)
            .collect(Collectors.toSet());
    return agentService.sharedProjections(shares.agents(actor)).stream()
        .filter(
            agent -> agent.environmentId() == null || environments.contains(agent.environmentId()))
        .map(
            agent -> {
              var cli = shares.cli(new AgentSharedProjection.Key(agent.ownerId(), agent.id()));
              return new ChatSpaceAgentDTO(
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
