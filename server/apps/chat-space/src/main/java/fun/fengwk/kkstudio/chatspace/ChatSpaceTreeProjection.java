package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.PublicThread;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.SessionTitle;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/** Builds the actor-visible ChatSpace directory projection shared by HTTP and event delivery. */
@Service
public class ChatSpaceTreeProjection {
  private final ChatSpaceDirectory directory;
  private final ChatSpaceCanvases canvases;
  private final HarnessPlacementQuery harness;

  public ChatSpaceTreeProjection(
      ChatSpaceDirectory directory, ChatSpaceCanvases canvases, HarnessPlacementQuery harness) {
    this.directory = directory;
    this.canvases = canvases;
    this.harness = harness;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ChatSpaceTreeDTO project(UUID actor, UUID spaceId) {
    var raw = directory.list(actor, spaceId);
    List<UUID> canvasIds =
        raw.items().stream()
            .map(ChatSpaceDirectory.Item::canvasId)
            .filter(Objects::nonNull)
            .toList();
    Map<UUID, String> titles = canvases.findTitles(canvasIds);
    var sessionIds =
        raw.items().stream()
            .map(ChatSpaceDirectory.Item::harnessSessionId)
            .filter(Objects::nonNull)
            .toList();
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
                        thread -> new ChatSpaceTreeDTO.Branch(thread.id(), thread.title()),
                        Collectors.toList())));
    return new ChatSpaceTreeDTO(
        Long.toString(raw.treeVersion()),
        raw.groups().stream()
            .map(
                group ->
                    new ChatSpaceTreeDTO.Group(
                        group.id(), group.parentId(), group.name(), group.position()))
            .toList(),
        raw.items().stream()
            .map(
                item ->
                    new ChatSpaceTreeDTO.Item(
                        item.id(),
                        item.groupId(),
                        item.position(),
                        item.canvasId() == null ? "SESSION" : "CANVAS",
                        item.harnessSessionId(),
                        item.canvasId(),
                        item.canvasId() == null ? null : titles.get(item.canvasId()),
                        item.harnessSessionId() == null
                            ? null
                            : sessionTitles.get(item.harnessSessionId()),
                        item.harnessSessionId() == null
                            ? null
                            : branches.getOrDefault(item.harnessSessionId(), List.of()),
                        item.environmentId(),
                        item.cwd(),
                        item.createdByUserId()))
            .toList());
  }
}
