package fun.fengwk.kkstudio.chatspace.http;

import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.chatspace.ChatSpaceCanvases;
import fun.fengwk.kkstudio.chatspace.ChatSpaceDirectory;
import fun.fengwk.kkstudio.chatspace.ChatSpaceInput;
import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessions;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.chatspace.ChatSpaceTreeProjection;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceAgentDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceArchiveDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceBranchCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceCanvasCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceCanvasCreatedDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceCanvasPatchDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceEnvironmentDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceGroupCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceGroupCreatedDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceGroupPatchDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceGroupPositionDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceItemPositionDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMemberDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMemberRequestDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpacePatchDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreatedDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionPatchDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeVersionDTO;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessTurnReceiptDTO;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations.AssetKind;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/chat-spaces")
public class ChatSpaceController {
  private static final String DEFAULT_TITLE = "My ChatSpace";

  private final ChatSpaceService spaces;
  private final ChatSpaceDirectory directory;
  private final ChatSpaceShares shares;
  private final ChatSpaceCanvases canvases;
  private final SpaceDirectoryInputs directoryInputs;
  private final EnvironmentService environmentService;
  private final AgentService agentService;
  private final ChatSpaceSessions sessions;
  private final ChatSpaceSessionCreation sessionCreation;
  private final ChatSpaceTreeProjection treeProjection;

  public ChatSpaceController(
      ChatSpaceService spaces,
      ChatSpaceDirectory directory,
      ChatSpaceShares shares,
      ChatSpaceCanvases canvases,
      SpaceDirectoryInputs directoryInputs,
      EnvironmentService environmentService,
      AgentService agentService,
      ChatSpaceSessions sessions,
      ChatSpaceSessionCreation sessionCreation,
      ChatSpaceTreeProjection treeProjection) {
    this.spaces = spaces;
    this.directory = directory;
    this.shares = shares;
    this.canvases = canvases;
    this.directoryInputs = directoryInputs;
    this.environmentService = environmentService;
    this.agentService = agentService;
    this.sessions = sessions;
    this.sessionCreation = sessionCreation;
    this.treeProjection = treeProjection;
  }

  @GetMapping
  public List<ChatSpaceDTO> list(StudioPrincipal actor) {
    return spaces.openWorkbench(actor.userId(), DEFAULT_TITLE).stream()
        .map(ChatSpaceController::toDto)
        .toList();
  }

  @PostMapping
  public ChatSpaceDTO create(StudioPrincipal actor, @RequestBody ChatSpaceCreateDTO request) {
    return toDto(spaces.create(actor.userId(), request.title()));
  }

  @PatchMapping("/{spaceId}")
  public ChatSpaceDTO rename(
      StudioPrincipal actor, @PathVariable UUID spaceId, @RequestBody ChatSpacePatchDTO request) {
    return toDto(
        spaces.rename(
            actor.userId(),
            spaceId,
            ChatSpaceInput.version(request.expectedVersion()),
            request.title()));
  }

  @PutMapping("/{spaceId}/archive")
  public ChatSpaceDTO archive(
      StudioPrincipal actor, @PathVariable UUID spaceId, @RequestBody ChatSpaceArchiveDTO request) {
    return toDto(
        spaces.setArchived(
            actor.userId(),
            spaceId,
            ChatSpaceInput.version(request.expectedVersion()),
            request.archived()));
  }

  @GetMapping("/{spaceId}/members")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<ChatSpaceMemberDTO> members(StudioPrincipal actor, @PathVariable UUID spaceId) {
    var members = spaces.members(actor.userId(), spaceId);
    Map<UUID, String> usernames =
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

  @PutMapping("/{spaceId}/members/{userId}")
  public void putMember(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID userId,
      @RequestBody ChatSpaceMemberRequestDTO request) {
    spaces.putMember(actor.userId(), spaceId, userId, request.role());
  }

  @DeleteMapping("/{spaceId}/members/{userId}")
  public void removeMember(
      StudioPrincipal actor, @PathVariable UUID spaceId, @PathVariable UUID userId) {
    spaces.removeMember(actor.userId(), spaceId, userId);
  }

  @DeleteMapping("/{spaceId}/membership")
  public void leave(StudioPrincipal actor, @PathVariable UUID spaceId) {
    spaces.removeMember(actor.userId(), spaceId, actor.userId());
  }

  @GetMapping("/{spaceId}/user-directory")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<SpaceDirectoryInputs.User> userDirectory(
      StudioPrincipal actor, @PathVariable UUID spaceId) {
    spaces.requireMember(actor.userId(), spaceId);
    return directoryInputs.enabledUsers();
  }

  @GetMapping("/{spaceId}/environments")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<ChatSpaceEnvironmentDTO> environments(
      StudioPrincipal actor, @PathVariable UUID spaceId) {
    List<UUID> shared = shares.sharedEnvironments(actor.userId(), spaceId);
    var sharedIds = Set.copyOf(shared);
    return directoryInputs.environments(actor.userId(), shared).stream()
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
                  status.ready(),
                  status.statusExpiresAt(),
                  summary.capabilities());
            })
        .toList();
  }

  @GetMapping("/{spaceId}/agents")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<ChatSpaceAgentDTO> agents(StudioPrincipal actor, @PathVariable UUID spaceId) {
    List<UUID> shared = shares.sharedAgents(actor.userId(), spaceId);
    Set<UUID> sharedIds = Set.copyOf(shared);
    var candidates = directoryInputs.agentCandidates(actor.userId(), shared);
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
                    agent.environmentReady(),
                    null))
        .toList();
  }

  @PutMapping("/{spaceId}/environments/{id}")
  public void shareEnvironment(
      StudioPrincipal actor, @PathVariable UUID spaceId, @PathVariable UUID id) {
    shares.share(actor.userId(), spaceId, AssetKind.ENVIRONMENT, id);
  }

  @DeleteMapping("/{spaceId}/environments/{id}")
  public void unshareEnvironment(
      StudioPrincipal actor, @PathVariable UUID spaceId, @PathVariable UUID id) {
    shares.unshare(actor.userId(), spaceId, AssetKind.ENVIRONMENT, id);
  }

  @PutMapping("/{spaceId}/agents/{id}")
  public void shareAgent(StudioPrincipal actor, @PathVariable UUID spaceId, @PathVariable UUID id) {
    shares.share(actor.userId(), spaceId, AssetKind.AGENT, id);
  }

  @DeleteMapping("/{spaceId}/agents/{id}")
  public void unshareAgent(
      StudioPrincipal actor, @PathVariable UUID spaceId, @PathVariable UUID id) {
    shares.unshare(actor.userId(), spaceId, AssetKind.AGENT, id);
  }

  @GetMapping("/{spaceId}/tree")
  public ChatSpaceTreeDTO tree(StudioPrincipal actor, @PathVariable UUID spaceId) {
    return treeProjection.project(actor.userId(), spaceId);
  }

  @PostMapping("/{spaceId}/groups")
  public ChatSpaceGroupCreatedDTO createGroup(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @RequestBody ChatSpaceGroupCreateDTO request) {
    var created =
        directory.createGroup(
            actor.userId(),
            spaceId,
            new ChatSpaceDirectory.CreateGroup(
                request.parentId(),
                request.name(),
                ChatSpaceInput.version(request.expectedTreeVersion())));
    return new ChatSpaceGroupCreatedDTO(created.group().id(), Long.toString(created.treeVersion()));
  }

  @PatchMapping("/{spaceId}/groups/{groupId}")
  public ChatSpaceTreeVersionDTO renameGroup(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID groupId,
      @RequestBody ChatSpaceGroupPatchDTO request) {
    return ChatSpaceTreeVersionDTO.of(
        directory.renameGroup(
            actor.userId(),
            spaceId,
            groupId,
            request.name(),
            ChatSpaceInput.version(request.expectedTreeVersion())));
  }

  @DeleteMapping("/{spaceId}/groups/{groupId}")
  public ChatSpaceTreeVersionDTO deleteGroup(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID groupId,
      @RequestParam String expectedTreeVersion) {
    return ChatSpaceTreeVersionDTO.of(
        directory.deleteGroup(
            actor.userId(), spaceId, groupId, ChatSpaceInput.version(expectedTreeVersion)));
  }

  @PutMapping("/{spaceId}/groups/{groupId}/position")
  public ChatSpaceTreeVersionDTO moveGroup(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID groupId,
      @RequestBody ChatSpaceGroupPositionDTO request) {
    return ChatSpaceTreeVersionDTO.of(
        directory.moveGroup(
            actor.userId(),
            spaceId,
            groupId,
            request.parentId(),
            request.position(),
            ChatSpaceInput.version(request.expectedTreeVersion())));
  }

  @PutMapping("/{spaceId}/items/{id}/position")
  public ChatSpaceTreeVersionDTO moveItem(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID id,
      @RequestBody ChatSpaceItemPositionDTO request) {
    return ChatSpaceTreeVersionDTO.of(
        directory.moveItem(
            actor.userId(),
            spaceId,
            id,
            request.groupId(),
            request.position(),
            ChatSpaceInput.version(request.expectedTreeVersion())));
  }

  @PostMapping("/{spaceId}/sessions")
  public ChatSpaceSessionCreatedDTO createSession(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody ChatSpaceSessionCreateDTO request) {
    return sessionCreation.create(actor.userId(), spaceId, ChatSpaceInput.uuid(key), request);
  }

  @PostMapping("/{spaceId}/threads/{sourceId}/branches")
  public HarnessTurnReceiptDTO createBranch(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID sourceId,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody ChatSpaceBranchCreateDTO request) {
    var receipt =
        sessionCreation.branch(
            actor.userId(), spaceId, sourceId, ChatSpaceInput.uuid(key), request);
    return new HarnessTurnReceiptDTO(
        receipt.sessionId().toString(),
        receipt.threadId().toString(),
        receipt.commandSequence(),
        receipt.turnId().toString());
  }

  @PatchMapping("/{spaceId}/sessions/{id}")
  public ChatSpaceTreeVersionDTO renameSession(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID id,
      @RequestBody ChatSpaceSessionPatchDTO request) {
    return ChatSpaceTreeVersionDTO.of(
        sessions.rename(
            actor.userId(),
            spaceId,
            id,
            request.title(),
            ChatSpaceInput.version(request.expectedTreeVersion())));
  }

  @DeleteMapping("/{spaceId}/sessions/{id}")
  public ChatSpaceTreeVersionDTO deleteSession(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID id,
      @RequestParam String expectedTreeVersion) {
    return ChatSpaceTreeVersionDTO.of(
        sessions.delete(actor.userId(), spaceId, id, ChatSpaceInput.version(expectedTreeVersion)));
  }

  @PostMapping("/{spaceId}/canvases")
  public ChatSpaceCanvasCreatedDTO createCanvas(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody ChatSpaceCanvasCreateDTO request) {
    var created =
        canvases.create(
            actor.userId(),
            spaceId,
            ChatSpaceInput.uuid(key),
            new ChatSpaceCanvases.CreateRequest(
                request.groupId(),
                request.title(),
                ChatSpaceInput.version(request.expectedTreeVersion())));
    return new ChatSpaceCanvasCreatedDTO(created.canvasId(), Long.toString(created.treeVersion()));
  }

  @PatchMapping("/{spaceId}/canvases/{id}")
  public ChatSpaceTreeVersionDTO renameCanvas(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID id,
      @RequestBody ChatSpaceCanvasPatchDTO request) {
    return ChatSpaceTreeVersionDTO.of(
        canvases.rename(
            actor.userId(),
            spaceId,
            id,
            request.title(),
            ChatSpaceInput.version(request.expectedTreeVersion()),
            ChatSpaceInput.version(request.expectedRevision())));
  }

  @DeleteMapping("/{spaceId}/canvases/{id}")
  public ChatSpaceTreeVersionDTO deleteCanvas(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID id,
      @RequestParam String expectedTreeVersion,
      @RequestParam String expectedRevision) {
    return ChatSpaceTreeVersionDTO.of(
        canvases.delete(
            actor.userId(),
            spaceId,
            id,
            ChatSpaceInput.version(expectedTreeVersion),
            ChatSpaceInput.version(expectedRevision)));
  }

  private static ChatSpaceDTO toDto(ChatSpaceService.Space space) {
    return new ChatSpaceDTO(
        space.id(),
        space.title(),
        space.defaultForUserId(),
        space.archivedAt(),
        Long.toString(space.version()),
        Long.toString(space.treeVersion()));
  }
}
