package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.PublicThread;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.SessionTitle;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/** Builds the actor-visible ChatSpace directory projection shared by HTTP and event delivery. */
@Service
public class ChatSpaceTreeProjection {
  private final ChatSpaceDirectory directory;
  private final HarnessPlacementQuery harness;
  private final ThreadWorkspaces workspaces;

  public ChatSpaceTreeProjection(
      ChatSpaceDirectory directory, HarnessPlacementQuery harness, ThreadWorkspaces workspaces) {
    this.directory = directory;
    this.harness = harness;
    this.workspaces = workspaces;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ChatSpaceTreeDTO project(UUID actor, UUID spaceId) {
    var raw = directory.list(actor, spaceId);
    var sessionIds = raw.sessions().stream().map(ChatSpaceDirectory.Session::id).toList();
    var sessionTitles =
        harness.sessions(sessionIds).stream()
            .collect(Collectors.toMap(SessionTitle::id, SessionTitle::title));
    var branches =
        harness.threads(sessionIds).stream()
            .filter(thread -> thread.id().equals(thread.rootId()))
            .collect(
                Collectors.groupingBy(
                    PublicThread::sessionId,
                    Collectors.mapping(
                        thread ->
                            new ChatSpaceTreeDTO.Branch(
                                thread.id(),
                                thread.title(),
                                workspaces
                                    .find(thread.id())
                                    .map(ThreadWorkspaces.Directory::cwd)
                                    .orElseThrow(
                                        () ->
                                            new IllegalStateException(
                                                "Public Thread workspace is missing"))),
                        Collectors.toList())));
    return new ChatSpaceTreeDTO(
        Long.toString(raw.treeVersion()),
        raw.groups().stream()
            .map(
                group ->
                    new ChatSpaceTreeDTO.Group(
                        group.id(), group.parentId(), group.name(), group.position()))
            .toList(),
        raw.sessions().stream()
            .map(
                session ->
                    new ChatSpaceTreeDTO.Session(
                        session.id(),
                        session.groupId(),
                        session.position(),
                        Objects.requireNonNull(sessionTitles.get(session.id())),
                        branches.getOrDefault(session.id(), List.of()),
                        session.environmentId(),
                        session.workspaceMode(),
                        session.cwd(),
                        session.createdByUserId()))
            .toList());
  }
}
