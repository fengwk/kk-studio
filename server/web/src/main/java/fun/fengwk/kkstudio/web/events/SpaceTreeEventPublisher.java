package fun.fengwk.kkstudio.web.events;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.studio.SpaceTreeProjection;
import fun.fengwk.kkstudio.studio.dto.SpaceTreeDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceTreeDTO.Folder;
import fun.fengwk.kkstudio.studio.dto.SpaceTreeDTO.Session;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reads the authoritative directory and compares two projections by ID. */
@Component
final class SpaceTreeEventPublisher {
  record Delta(
      List<Folder> folders,
      List<Session> sessions,
      List<Long> removedFolderIds,
      List<Long> removedSessionIds) {}

  private final SpaceTreeProjection projection;

  SpaceTreeEventPublisher(SpaceTreeProjection projection) {
    this.projection = projection;
  }

  SpaceTreeDTO project(Long actor, Long space) {
    return projection.project(actor, space);
  }

  static Delta diff(SpaceTreeDTO before, SpaceTreeDTO after) {
    Map<Long, Folder> oldFolders = new LinkedHashMap<>();
    Map<Long, Folder> newFolders = new LinkedHashMap<>();
    before.folders().forEach(folder -> oldFolders.put(folder.id(), folder));
    after.folders().forEach(folder -> newFolders.put(folder.id(), folder));
    Map<Long, Session> oldSessions = new LinkedHashMap<>();
    Map<Long, Session> newSessions = new LinkedHashMap<>();
    before.sessions().forEach(session -> oldSessions.put(session.id(), session));
    after.sessions().forEach(session -> newSessions.put(session.id(), session));
    List<Folder> folders =
        after.folders().stream()
            .filter(folder -> !folder.equals(oldFolders.get(folder.id())))
            .toList();
    List<Session> sessions =
        after.sessions().stream()
            .filter(session -> !session.equals(oldSessions.get(session.id())))
            .toList();
    List<Long> removedFolders = removedIds(oldFolders, newFolders);
    List<Long> removedSessions = removedIds(oldSessions, newSessions);
    if (folders.isEmpty()
        && sessions.isEmpty()
        && removedFolders.isEmpty()
        && removedSessions.isEmpty()) {
      return null;
    }
    return new Delta(folders, sessions, removedFolders, removedSessions);
  }

  private static List<Long> removedIds(Map<Long, ?> before, Map<Long, ?> after) {
    return before.keySet().stream().filter(id -> !after.containsKey(id)).toList();
  }
}
