package fun.fengwk.kkstudio.web.events;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.chatspace.ChatSpaceTreeProjection;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO.Group;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO.Session;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reads the authoritative directory and compares two projections by ID. */
@Component
final class ChatSpaceTreeEventPublisher {
  record Delta(
      List<Group> groups,
      List<Session> sessions,
      List<Long> removedGroupIds,
      List<Long> removedSessionIds) {}

  private final ChatSpaceTreeProjection projection;

  private final SpaceRelations relations;

  ChatSpaceTreeEventPublisher(ChatSpaceTreeProjection projection, SpaceRelations relations) {
    this.relations = relations;
    this.projection = projection;
  }

  boolean isOwner(Long actor, Long space) {
    return relations.membership(space, actor).orElse(null) == SpaceRelations.Role.OWNER;
  }

  ChatSpaceTreeDTO project(Long actor, Long space) {
    return projection.project(actor, space);
  }

  static Delta diff(ChatSpaceTreeDTO before, ChatSpaceTreeDTO after) {
    Map<Long, Group> oldGroups = new LinkedHashMap<>();
    Map<Long, Group> newGroups = new LinkedHashMap<>();
    before.groups().forEach(group -> oldGroups.put(group.id(), group));
    after.groups().forEach(group -> newGroups.put(group.id(), group));
    Map<Long, Session> oldSessions = new LinkedHashMap<>();
    Map<Long, Session> newSessions = new LinkedHashMap<>();
    before.sessions().forEach(session -> oldSessions.put(session.id(), session));
    after.sessions().forEach(session -> newSessions.put(session.id(), session));
    List<Group> groups =
        after.groups().stream().filter(group -> !group.equals(oldGroups.get(group.id()))).toList();
    List<Session> sessions =
        after.sessions().stream()
            .filter(session -> !session.equals(oldSessions.get(session.id())))
            .toList();
    List<Long> removedGroups = removedIds(oldGroups, newGroups);
    List<Long> removedSessions = removedIds(oldSessions, newSessions);
    if (groups.isEmpty()
        && sessions.isEmpty()
        && removedGroups.isEmpty()
        && removedSessions.isEmpty()) {
      return null;
    }
    return new Delta(groups, sessions, removedGroups, removedSessions);
  }

  private static List<Long> removedIds(Map<Long, ?> before, Map<Long, ?> after) {
    return before.keySet().stream().filter(id -> !after.containsKey(id)).toList();
  }
}
