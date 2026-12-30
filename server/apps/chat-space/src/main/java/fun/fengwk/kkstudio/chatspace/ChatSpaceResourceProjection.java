package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceAgentDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceEnvironmentDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMemberDTO;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;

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
        .map(
            member ->
                new ChatSpaceMemberDTO(
                    member.userId(), member.role(), usernames.get(member.userId())))
        .toList();
  }

  public List<SpaceDirectoryInputs.User> userDirectory(Long actor, Long spaceId) {
    spaces.requireMember(actor, spaceId);
    return directoryInputs.enabledUsers();
  }

  public List<ChatSpaceEnvironmentDTO> environments(Long actor, Long spaceId) {
    List<Long> shared = shares.sharedEnvironments(actor, spaceId);
    Set<Long> sharedIds = Set.copyOf(shared);
    return directoryInputs.environments(actor, shared).stream()
        .map(
            environment -> {
              var summary =
                  environmentService.connectionSummary(EnvironmentId.of(environment.id()));
              var status = summary.status();
              return new ChatSpaceEnvironmentDTO(
                  environment.id(),
                  environment.name(),
                  environment.ownerId(),
                  sharedIds.contains(environment.id()),
                  status.status(),
                  status.statusExpiresAt(),
                  summary.capabilities());
            })
        .toList();
  }

  public List<ChatSpaceAgentDTO> agents(Long actor, Long spaceId) {
    List<Long> shared = shares.sharedAgents(actor, spaceId);
    Set<Long> sharedIds = Set.copyOf(shared);
    var candidates = directoryInputs.agentCandidates(actor, shared);
    return agentService.sharedProjections(candidates).stream()
        .map(
            agent ->
                new ChatSpaceAgentDTO(
                    agent.id(),
                    agent.ownerId(),
                    sharedIds.contains(agent.id()),
                    agent.name(),
                    agent.description(),
                    agent.driver(),
                    agent.runtime(),
                    agent.environmentId(),
                    agent.environmentName(),
                    agent.environmentReady()))
        .toList();
  }
}
