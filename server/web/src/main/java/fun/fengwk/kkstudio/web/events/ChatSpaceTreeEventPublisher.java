package fun.fengwk.kkstudio.web.events;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceTreeProjection;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO.Group;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO.Session;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/** Builds bounded, actor-isolated resumable deltas from authoritative ChatSpace projections. */
@Component
final class ChatSpaceTreeEventPublisher {
  private static final int MAX_CACHE_KEYS = 256;
  private static final int MAX_VERSIONS_PER_KEY = 32;

  record Delta(
      String cursor,
      String fromCursor,
      List<Group> groups,
      List<Session> sessions,
      List<UUID> removedGroupIds,
      List<UUID> removedSessionIds) {}

  record Initial(
      ChatSpaceTreeDTO snapshot, Delta delta, ChatSpaceTreeDTO current, boolean resync) {}

  record Advance(Delta delta, boolean resync) {}

  static final class State {
    private final UUID actor;
    private final UUID space;
    private ChatSpaceTreeDTO current;

    final ReentrantLock lock = new ReentrantLock();

    private State(UUID actor, UUID space, ChatSpaceTreeDTO current) {
      this.actor = actor;
      this.space = space;
      this.current = current;
    }
  }

  private record Key(UUID actor, UUID space) {}

  private final ChatSpaceTreeProjection projection;
  private final ChatSpaceService spaces;
  private final LinkedHashMap<Key, TreeMap<Long, ChatSpaceTreeDTO>> cache =
      new LinkedHashMap<>(16, 0.75f, true);

  ChatSpaceTreeEventPublisher(ChatSpaceTreeProjection projection, ChatSpaceService spaces) {
    this.projection = projection;
    this.spaces = spaces;
  }

  Initial initialize(UUID actor, UUID space, String afterCursor) {
    ChatSpaceTreeDTO current = project(actor, space);
    if (afterCursor == null) {
      return new Initial(current, null, current, false);
    }
    long from = Long.parseLong(afterCursor);
    long to = version(current);
    if (from == to) {
      return new Initial(null, null, current, false);
    }
    ChatSpaceTreeDTO previous;
    synchronized (cache) {
      TreeMap<Long, ChatSpaceTreeDTO> versions = cache.get(new Key(actor, space));
      previous = versions == null ? null : versions.get(from);
      if (previous == null || to < from) {
        return new Initial(null, null, current, true);
      }
    }
    return new Initial(null, diff(previous, current), current, false);
  }

  State state(UUID actor, UUID space, ChatSpaceTreeDTO snapshot) {
    return new State(actor, space, snapshot);
  }

  /**
   * Reads only after NotificationBus registration. A matching version avoids the full projection;
   * when it advances, diff the exact cached base against the authoritative current projection.
   */
  Advance advance(State state) {
    ChatSpaceTreeDTO previous = state.current;
    long from = version(previous);
    long currentVersion = spaces.requireMember(state.actor, state.space).treeVersion();
    if (from == currentVersion) {
      return new Advance(null, false);
    }
    if (currentVersion < from) {
      return new Advance(null, true);
    }
    ChatSpaceTreeDTO current = project(state.actor, state.space);
    if (version(current) < from) {
      state.current = current;
      return new Advance(null, true);
    }
    state.current = current;
    return new Advance(diff(previous, current), false);
  }

  private ChatSpaceTreeDTO project(UUID actor, UUID space) {
    ChatSpaceTreeDTO value = projection.project(actor, space);
    long version = version(value);
    synchronized (cache) {
      Key key = new Key(actor, space);
      TreeMap<Long, ChatSpaceTreeDTO> versions =
          cache.computeIfAbsent(key, ignored -> new TreeMap<>());
      versions.put(version, value);
      while (versions.size() > MAX_VERSIONS_PER_KEY) {
        versions.pollFirstEntry();
      }
      while (cache.size() > MAX_CACHE_KEYS) {
        cache.remove(cache.keySet().iterator().next());
      }
    }
    return value;
  }

  private static long version(ChatSpaceTreeDTO tree) {
    return Long.parseLong(tree.treeVersion());
  }

  private static Delta diff(ChatSpaceTreeDTO before, ChatSpaceTreeDTO after) {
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
    return new Delta(
        after.treeVersion(),
        before.treeVersion(),
        groups,
        sessions,
        removedGroups,
        removedSessions);
  }

  private static List<UUID> removedIds(Map<UUID, ?> before, Map<UUID, ?> after) {
    List<UUID> removed = new ArrayList<>();
    before.keySet().stream().filter(id -> !after.containsKey(id)).forEach(removed::add);
    return List.copyOf(removed);
  }
}
