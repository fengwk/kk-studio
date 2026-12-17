package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasDocuments;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Creates and deletes Canvas placements while keeping their document lifecycle in Canvas. */
@Service
public class ChatSpaceCanvases {

  private static final String ITEM_RESOURCE = "chat-space-item";

  private final ChatSpaceService spaces;
  private final JdbcClient jdbc;
  private final CanvasDocuments canvases;

  public ChatSpaceCanvases(ChatSpaceService spaces, JdbcClient jdbc, CanvasDocuments canvases) {
    this.spaces = spaces;
    this.jdbc = jdbc;
    this.canvases = canvases;
  }

  /** Called by the directory projection with IDs already checked for membership. */
  public Map<UUID, String> findTitles(Collection<UUID> ids) {
    return canvases.findTitles(ids);
  }

  public record CreateRequest(@Nullable UUID groupId, String title, long expectedTreeVersion) {}

  public record CreatedCanvas(UUID canvasId, long treeVersion) {}

  private record CreationReceipt(String createRequestHash, Long createdTreeVersion) {}

  private record Placement(@Nullable UUID groupId, int position) {}

  /** Creates a Canvas at the end of its requested group, or replays its original receipt. */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public CreatedCanvas create(UUID actor, UUID spaceId, UUID key, CreateRequest request) {
    var space = spaces.lockMember(actor, spaceId);
    if (key == null || request == null) {
      throw DomainException.validationReason(
          "INVALID_ARGUMENT", "Idempotency key and Canvas creation request are required");
    }

    String title = normalizedTitle(request.title());
    UUID canvasId = canvasId(actor, spaceId, key);
    String hash = fingerprint(request.groupId(), title, request.expectedTreeVersion());
    var replay = receipt(spaceId, canvasId);
    if (replay.isPresent()) {
      CreationReceipt original = replay.get();
      if (!hash.equals(original.createRequestHash())) {
        throw DomainException.conflict(
            "IDEMPOTENCY_KEY_REUSED", "Creation key already used for a different request");
      }
      return new CreatedCanvas(canvasId, original.createdTreeVersion());
    }

    requireTreeVersion(space, request.expectedTreeVersion());
    requireGroup(spaceId, request.groupId());
    int position = nextPosition(spaceId, request.groupId());

    canvases.create(canvasId, title);
    jdbc.sql(
            """
            insert into chat_space_item (chat_space_id, group_id, position, canvas_id,
                created_by_user_id, create_request_hash, created_tree_version)
            values (:space, :group, :position, :canvas, :actor, :hash, :version)
            """)
        .param("space", spaceId)
        .param("group", request.groupId())
        .param("position", position)
        .param("canvas", canvasId)
        .param("actor", actor)
        .param("hash", hash)
        .param("version", space.treeVersion() + 1)
        .update();
    return new CreatedCanvas(canvasId, spaces.advanceTree(spaceId));
  }

  /** Renames a placed Canvas document and advances the directory version atomically. */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public long rename(
      UUID actor,
      UUID spaceId,
      UUID canvasId,
      String title,
      long expectedTreeVersion,
      long expectedRevision) {
    var space = spaces.lockMember(actor, spaceId);
    requireTreeVersion(space, expectedTreeVersion);
    placement(spaceId, canvasId);
    canvases.rename(canvasId, title, expectedRevision);
    return spaces.advanceTree(spaceId);
  }

  /** Removes the placement and deeply deletes its Canvas in the same transaction. */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public long delete(
      UUID actor, UUID spaceId, UUID canvasId, long expectedTreeVersion, long expectedRevision) {
    var space = spaces.lockMember(actor, spaceId);
    Placement placement = placement(spaceId, canvasId);
    requireTreeVersion(space, expectedTreeVersion);

    jdbc.sql(
            """
            select id from chat_space_item where chat_space_id = :space
              and group_id is not distinct from :group and position >= :position
            order by id for update
            """)
        .param("space", spaceId)
        .param("group", placement.groupId())
        .param("position", placement.position())
        .query(UUID.class)
        .list();
    jdbc.sql("delete from chat_space_item where chat_space_id = :space and canvas_id = :canvas")
        .param("space", spaceId)
        .param("canvas", canvasId)
        .update();
    jdbc.sql(
            """
            update chat_space_item set position = position - 1 where chat_space_id = :space
              and group_id is not distinct from :group and position > :position
            """)
        .param("space", spaceId)
        .param("group", placement.groupId())
        .param("position", placement.position())
        .update();

    canvases.delete(canvasId, expectedRevision);
    return spaces.advanceTree(spaceId);
  }

  private Optional<CreationReceipt> receipt(UUID spaceId, UUID canvasId) {
    return jdbc.sql(
            "select create_request_hash, created_tree_version "
                + "from chat_space_item where chat_space_id = :space and canvas_id = :canvas")
        .param("space", spaceId)
        .param("canvas", canvasId)
        .query(CreationReceipt.class)
        .optional();
  }

  private Placement placement(UUID spaceId, UUID canvasId) {
    return jdbc.sql(
            "select group_id, position from chat_space_item "
                + "where chat_space_id = :space and canvas_id = :canvas")
        .param("space", spaceId)
        .param("canvas", canvasId)
        .query(Placement.class)
        .optional()
        .orElseThrow(() -> notFound(ITEM_RESOURCE));
  }

  private void requireGroup(UUID spaceId, @Nullable UUID groupId) {
    if (groupId != null
        && jdbc.sql(
                "select id from chat_space_group where chat_space_id = :space and id = :group for key share")
            .param("space", spaceId)
            .param("group", groupId)
            .query(UUID.class)
            .optional()
            .isEmpty()) {
      throw notFound("chat-space-group");
    }
  }

  private int nextPosition(UUID spaceId, @Nullable UUID groupId) {
    return jdbc.sql(
            "select coalesce(max(position) + 1, 0) from chat_space_item "
                + "where chat_space_id = :space and group_id is not distinct from :group")
        .param("space", spaceId)
        .param("group", groupId)
        .query(Integer.class)
        .single();
  }

  private static String normalizedTitle(String requested) {
    if (requested == null) {
      throw DomainException.validation("title", "title must not be null");
    }
    String title = requested.strip();
    if (title.isEmpty()) {
      throw DomainException.validation("title", "title must not be blank");
    }
    if (title.length() > 256) {
      throw DomainException.validation("title", "title must not exceed 256 characters");
    }
    for (int index = 0; index < title.length(); index++) {
      if (Character.isISOControl(title.charAt(index))) {
        throw DomainException.validation("title", "title must not contain control characters");
      }
    }
    return title;
  }

  private static String fingerprint(
      @Nullable UUID groupId, String normalizedTitle, long expectedTreeVersion) {
    String normalizedRequest =
        "chat-space-canvas-create-v1\n"
            + (groupId == null ? "<root>" : groupId.toString())
            + "\n"
            + expectedTreeVersion
            + "\n"
            + normalizedTitle.length()
            + ":"
            + normalizedTitle;
    return Sha256.hex(normalizedRequest.getBytes(StandardCharsets.UTF_8));
  }

  private static UUID canvasId(UUID actor, UUID spaceId, UUID key) {
    String scope = "chat-space-canvas:" + actor + ":" + spaceId + ":" + key;
    return UUID.nameUUIDFromBytes(scope.getBytes(StandardCharsets.UTF_8));
  }

  private static void requireTreeVersion(ChatSpaceService.Space space, long expected) {
    if (space.treeVersion() != expected) {
      throw DomainException.versionConflict("chat-space-tree", expected, space.treeVersion());
    }
  }

  private static DomainException notFound(String resource) {
    return DomainException.notFound(resource, "RESOURCE_NOT_FOUND", "Resource not found");
  }
}
