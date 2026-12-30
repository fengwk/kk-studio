package fun.fengwk.kkstudio.harness.api.history;

import java.time.Instant;
import java.util.Objects;

/**
 * Session Entry Tree 上不可变的追加节点。
 *
 * <p>ROOT 没有 parent，其他 Entry 必须指向同一 Session 内的一个 parent Entry。
 */
public record Entry(
    Long id, Long sessionId, Long parentEntryId, EntryPayload payload, Instant createdAt) {

  public Entry {
    if (id != null && id <= 0) {
      throw new IllegalArgumentException("id must be positive");
    }
    if (sessionId != null && sessionId <= 0) {
      throw new IllegalArgumentException("sessionId must be positive");
    }
    if (parentEntryId != null && parentEntryId <= 0) {
      throw new IllegalArgumentException("parentEntryId must be positive");
    }
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(sessionId, "sessionId");
    payload = Objects.requireNonNull(payload, "payload");
    createdAt = Objects.requireNonNull(createdAt, "createdAt");
    if (payload.type().isRoot()) {
      if (parentEntryId != null) {
        throw new IllegalArgumentException("ROOT entry must not carry parentEntryId");
      }
    } else if (parentEntryId == null) {
      throw new IllegalArgumentException("non-ROOT entry must carry a parentEntryId");
    }
  }
}
