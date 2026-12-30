package fun.fengwk.kkstudio.studio;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.PublicThread;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.SessionTitle;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery.MergeThread;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.store.HarnessThreadTreeActorQuery;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceTreeDTO;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Builds the actor-visible ChatSpace directory projection shared by HTTP and event delivery. */
@Service
public class ChatSpaceTreeProjection {
  private final ChatSpaceDirectory directory;
  private final HarnessPlacementQuery harness;
  private final ChatSpaceThreadWorkspaces workspaces;
  private final WorkspaceMergeRuntimeQuery heads;
  private final HarnessThreadTreeActorQuery agents;
  private final ChatSpaceShares shares;

  public ChatSpaceTreeProjection(
      ChatSpaceDirectory directory,
      HarnessPlacementQuery harness,
      ChatSpaceThreadWorkspaces workspaces,
      WorkspaceMergeRuntimeQuery heads,
      HarnessThreadTreeActorQuery agents,
      ChatSpaceShares shares) {
    this.heads = heads;
    this.agents = agents;
    this.shares = shares;
    this.directory = directory;
    this.harness = harness;
    this.workspaces = workspaces;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ChatSpaceTreeDTO project(Long actor, Long spaceId) {
    var raw = directory.list(actor, spaceId);
    var sessionIds = raw.sessions().stream().map(ChatSpaceDirectory.Session::id).toList();
    var sessionTitles =
        harness.sessions(sessionIds).stream()
            .collect(Collectors.toMap(SessionTitle::id, SessionTitle::title));
    var publicRoots =
        harness.threads(sessionIds).stream()
            .filter(thread -> thread.id().equals(thread.rootId()))
            .toList();
    var publicThreads =
        publicRoots.stream().collect(Collectors.groupingBy(PublicThread::sessionId));
    var ids = publicRoots.stream().map(PublicThread::id).toList();
    var headIds =
        heads.findThreads(ids).stream()
            .collect(Collectors.toMap(MergeThread::id, MergeThread::headEntryId));
    boolean hasManaged =
        raw.sessions().stream()
            .anyMatch(session -> session.workspaceMode() == WorkspaceMode.MANAGED);
    Map<Long, String> managedCwds = hasManaged ? workspaces.findManagedCwds(spaceId) : Map.of();
    Set<Long> comparable =
        hasManaged ? comparableTargets(actor, raw.sessions(), publicThreads) : Set.of();
    return new ChatSpaceTreeDTO(
        raw.groups().stream()
            .map(
                group ->
                    new ChatSpaceTreeDTO.Group(
                        group.id(), group.parentId(), group.name(), group.position()))
            .toList(),
        raw.sessions().stream()
            .map(
                session -> {
                  List<PublicThread> roots = publicThreads.getOrDefault(session.id(), List.of());
                  List<ChatSpaceTreeDTO.Thread> threads =
                      roots.stream()
                          .map(
                              thread ->
                                  new ChatSpaceTreeDTO.Thread(
                                      thread.id(),
                                      thread.title(),
                                      session.workspaceMode() == WorkspaceMode.MANAGED
                                          ? Objects.requireNonNull(
                                              managedCwds.get(thread.id()),
                                              "Managed Thread workspace is missing")
                                          : Objects.requireNonNull(
                                              session.cwd(), "EXISTING session cwd"),
                                      Objects.requireNonNull(headIds.get(thread.id())),
                                      comparable.contains(thread.id())))
                          .toList();
                  return new ChatSpaceTreeDTO.Session(
                      session.id(),
                      session.groupId(),
                      session.position(),
                      Objects.requireNonNull(sessionTitles.get(session.id())),
                      threads,
                      session.environmentId(),
                      session.workspaceMode(),
                      session.cwd(),
                      session.createdByUserId());
                })
            .toList());
  }

  private Set<Long> comparableTargets(
      Long actor, List<ChatSpaceDirectory.Session> sessions, Map<Long, List<PublicThread>> roots) {
    var environments =
        shares.environments(actor).stream()
            .map(SpaceDirectoryInputs.Environment::id)
            .collect(Collectors.toSet());
    var ids =
        sessions.stream()
            .filter(
                session ->
                    session.workspaceMode() == WorkspaceMode.MANAGED
                        && environments.contains(session.environmentId()))
            .map(session -> roots.getOrDefault(session.id(), List.of()))
            .filter(branches -> branches.size() > 1)
            .flatMap(List::stream)
            .map(PublicThread::id)
            .toList();
    if (ids.isEmpty()) {
      return Set.of();
    }
    var current = agents.currentAgentIds(ids);
    var referenced = Set.copyOf(current.values());
    var readable =
        shares.agents(actor).stream()
            .filter(key -> referenced.contains(key.id()))
            .filter(key -> shares.canReadWithCli(actor, key))
            .map(key -> key.id())
            .collect(Collectors.toSet());
    return ids.stream()
        .filter(id -> readable.contains(current.get(id)))
        .collect(Collectors.toSet());
  }
}
