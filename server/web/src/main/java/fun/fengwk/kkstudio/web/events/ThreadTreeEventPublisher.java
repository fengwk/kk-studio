package fun.fengwk.kkstudio.web.events;

import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadTreeNodeDTO;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/** Builds actor-scoped, resumable execution-tree deltas from the authenticated HTTP projection. */
@Component
final class ThreadTreeEventPublisher {
  private static final int MAX_CACHE_KEYS = 256;
  private static final int MAX_CURSORS_PER_KEY = 16;
  private static final HexFormat HEX = HexFormat.of();

  record Delta(
      String cursor,
      String fromCursor,
      List<HarnessThreadTreeNodeDTO> nodes,
      List<String> removedThreadIds) {}

  record Initial(
      String cursor,
      List<HarnessThreadTreeNodeDTO> snapshot,
      Delta delta,
      List<HarnessThreadTreeNodeDTO> current,
      boolean resync) {}

  record Advance(Delta delta, boolean resync) {}

  record Snapshot(String cursor, List<HarnessThreadTreeNodeDTO> nodes) {}

  static final class State {
    private final StudioPrincipal actor;
    private final UUID rootThreadId;
    private String cursor;
    private List<HarnessThreadTreeNodeDTO> nodes;

    final ReentrantLock lock = new ReentrantLock();

    private State(
        StudioPrincipal actor,
        UUID rootThreadId,
        String cursor,
        List<HarnessThreadTreeNodeDTO> nodes) {
      this.actor = actor;
      this.rootThreadId = rootThreadId;
      this.cursor = cursor;
      this.nodes = nodes;
    }
  }

  private record Key(UUID actorId, UUID rootThreadId) {}

  private final HarnessThreadService threadService;
  private final ObjectMapper mapper;
  private final LinkedHashMap<Key, LinkedHashMap<String, List<HarnessThreadTreeNodeDTO>>> cache =
      new LinkedHashMap<>(16, 0.75f, true);

  ThreadTreeEventPublisher(HarnessThreadService threadService, JsonMapper mapper) {
    this.threadService = threadService;
    this.mapper = mapper;
  }

  Initial initialize(StudioPrincipal actor, UUID rootThreadId, String afterCursor) {
    Projection current = project(actor, rootThreadId);
    if (afterCursor == null) {
      return new Initial(current.cursor(), current.nodes(), null, current.nodes(), false);
    }
    if (afterCursor.equals(current.cursor())) {
      return new Initial(current.cursor(), null, null, current.nodes(), false);
    }
    List<HarnessThreadTreeNodeDTO> previous;
    synchronized (cache) {
      Map<String, List<HarnessThreadTreeNodeDTO>> versions =
          cache.get(new Key(actor.userId(), rootThreadId));
      previous = versions == null ? null : versions.get(afterCursor);
    }
    if (previous == null) {
      return new Initial(current.cursor(), null, null, current.nodes(), true);
    }
    return new Initial(
        current.cursor(),
        null,
        diff(afterCursor, previous, current.cursor(), current.nodes()),
        current.nodes(),
        false);
  }

  State state(
      StudioPrincipal actor,
      UUID rootThreadId,
      String cursor,
      List<HarnessThreadTreeNodeDTO> nodes) {
    return new State(actor, rootThreadId, cursor, List.copyOf(nodes));
  }

  Snapshot refresh(State state) {
    Projection current = project(state.actor, state.rootThreadId);
    state.cursor = current.cursor();
    state.nodes = current.nodes();
    return new Snapshot(current.cursor(), current.nodes());
  }

  /** The supplied actor and root are validated again by HarnessThreadService for every read. */
  Advance advance(State state) {
    Projection current = project(state.actor, state.rootThreadId);
    if (current.cursor().equals(state.cursor)) {
      return new Advance(null, false);
    }
    Delta delta = diff(state.cursor, state.nodes, current.cursor(), current.nodes());
    state.cursor = current.cursor();
    state.nodes = current.nodes();
    return new Advance(delta, false);
  }

  private Projection project(StudioPrincipal actor, UUID rootThreadId) {
    List<HarnessThreadTreeNodeDTO> nodes = List.copyOf(threadService.getTree(actor, rootThreadId));
    String cursor = cursor(nodes);
    synchronized (cache) {
      Key key = new Key(actor.userId(), rootThreadId);
      LinkedHashMap<String, List<HarnessThreadTreeNodeDTO>> cursors =
          cache.computeIfAbsent(key, ignored -> new LinkedHashMap<>());
      cursors.put(cursor, nodes);
      while (cursors.size() > MAX_CURSORS_PER_KEY) {
        cursors.remove(cursors.keySet().iterator().next());
      }
      while (cache.size() > MAX_CACHE_KEYS) {
        cache.remove(cache.keySet().iterator().next());
      }
    }
    return new Projection(cursor, nodes);
  }

  private String cursor(List<HarnessThreadTreeNodeDTO> nodes) {
    ArrayNode canonical = mapper.createArrayNode();
    for (HarnessThreadTreeNodeDTO node : nodes) {
      canonical.add(canonicalize(mapper.valueToTree(node)));
    }
    try {
      byte[] bytes = mapper.writeValueAsBytes(canonical);
      return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (JacksonException error) {
      throw new IllegalStateException("cannot encode canonical thread tree", error);
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("SHA-256 is unavailable", error);
    }
  }

  private JsonNode canonicalize(JsonNode node) {
    if (node.isObject()) {
      TreeMap<String, JsonNode> fields = new TreeMap<>();
      node.properties().forEach(entry -> fields.put(entry.getKey(), entry.getValue()));
      ObjectNode ordered = mapper.createObjectNode();
      fields.forEach((name, value) -> ordered.set(name, canonicalize(value)));
      return ordered;
    }
    if (node.isArray()) {
      ArrayNode ordered = mapper.createArrayNode();
      node.forEach(value -> ordered.add(canonicalize(value)));
      return ordered;
    }
    return node.deepCopy();
  }

  private static Delta diff(
      String fromCursor,
      List<HarnessThreadTreeNodeDTO> before,
      String cursor,
      List<HarnessThreadTreeNodeDTO> after) {
    Map<String, HarnessThreadTreeNodeDTO> oldNodes = new LinkedHashMap<>();
    Map<String, HarnessThreadTreeNodeDTO> newNodes = new LinkedHashMap<>();
    before.forEach(node -> oldNodes.put(node.getThreadId(), node));
    after.forEach(node -> newNodes.put(node.getThreadId(), node));
    List<HarnessThreadTreeNodeDTO> upserts =
        after.stream().filter(node -> !node.equals(oldNodes.get(node.getThreadId()))).toList();
    List<String> removed = new ArrayList<>();
    before.stream()
        .map(HarnessThreadTreeNodeDTO::getThreadId)
        .filter(threadId -> !newNodes.containsKey(threadId))
        .forEach(removed::add);
    return new Delta(cursor, fromCursor, upserts, List.copyOf(removed));
  }

  private record Projection(String cursor, List<HarnessThreadTreeNodeDTO> nodes) {}
}
