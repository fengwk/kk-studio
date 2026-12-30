package fun.fengwk.kkstudio.web.events;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.chatspace.ChatSpaceTreeProjection;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO.Group;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO.Session;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Reads the authoritative directory and compares two projections by ID. */
@Component
final class ChatSpaceTreeEventPublisher {
  record Delta(
      List<Group> groups,
      List<Session> sessions,
      List<UUID> removedGroupIds,
      List<UUID> removedSessionIds) {}

  private final ChatSpaceTreeProjection projection;

  ChatSpaceTreeEventPublisher(ChatSpaceTreeProjection projection) {
    this.projection = projection;
  }

  ChatSpaceTreeDTO project(UUID actor, UUID space) {
    return projection.project(actor, space);
  }

  static Delta diff(ChatSpaceTreeDTO before, ChatSpaceTreeDTO after) {
    Map<UUID, Group> oldGroups = new LinkedHashMap<>();
    Map<UUID, Group> newGroups = new LinkedHashMap<>();
    before.groups().forEach(group -> oldGroups.put(group.id(), group));
    after.groups().forEach(group -> newGroups.put(group.id(), group));
    Map<UUID, Session> oldSessions = new LinkedHashMap<>();
    Map<UUID, Session> newSessions = new LinkedHashMap<>();
    before.sessions().forEach(session -> oldSessions.put(session.id(), session));
    after.sessions().forEach(session -> newSessions.put(session.id(), session));
    List<Group> groups =
        after.groups().stream().filter(group -> !group.equals(oldGroups.get(group.id()))).toList();
    List<Session> sessions =
        after.sessions().stream()
            .filter(session -> !session.equals(oldSessions.get(session.id())))
            .toList();
    List<UUID> removedGroups = removedIds(oldGroups, newGroups);
    List<UUID> removedSessions = removedIds(oldSessions, newSessions);
    if (groups.isEmpty()
        && sessions.isEmpty()
        && removedGroups.isEmpty()
        && removedSessions.isEmpty()) {
      return null;
    }
    return new Delta(groups, sessions, removedGroups, removedSessions);
  }

  private static List<UUID> removedIds(Map<UUID, ?> before, Map<UUID, ?> after) {
    return before.keySet().stream().filter(id -> !after.containsKey(id)).toList();
  }
}
