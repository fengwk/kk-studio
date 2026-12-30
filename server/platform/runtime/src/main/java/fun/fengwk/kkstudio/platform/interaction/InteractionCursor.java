package fun.fengwk.kkstudio.platform.interaction;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.common.number.DecimalLongs;

import java.time.Instant;
import java.util.Objects;

/**
 * 待处理分页的 keyset 游标：{@code <epochMilli>:<id>}，精确对应 storage 的 {@code (created_at, id)} 排序键。
 *
 * <p>对外只编码已返回给调用方的最后一项；源扫描使用各自的内部位置。
 */
final class InteractionCursor {

  private final @Nullable Instant createdAt;
  private final @Nullable Long id;

  InteractionCursor(@Nullable Instant createdAt, @Nullable Long id) {
    this.createdAt = createdAt;
    this.id = id;
  }

  static InteractionCursor start() {
    return new InteractionCursor(null, null);
  }

  /** 解析客户端回传的游标；空游标表示首屏，非法形状抛 {@link IllegalArgumentException}（翻译为 400）。 */
  static InteractionCursor parse(String cursor) {
    if (cursor == null || cursor.isBlank()) {
      return start();
    }
    int separator = cursor.indexOf(':');
    if (separator <= 0 || separator == cursor.length() - 1) {
      throw new IllegalArgumentException("cursor must be <epochMilli>:<id>");
    }
    long epochMilli;
    try {
      epochMilli = Long.parseLong(cursor.substring(0, separator));
    } catch (NumberFormatException error) {
      throw new IllegalArgumentException("cursor must be <epochMilli>:<id>", error);
    }
    if (epochMilli < 0) {
      throw new IllegalArgumentException("cursor must be <epochMilli>:<id>");
    }
    String idText = cursor.substring(separator + 1);
    try {
      return new InteractionCursor(
          Instant.ofEpochMilli(epochMilli), DecimalLongs.parsePositive(idText, "cursor"));
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException("cursor must be <epochMilli>:<id>", error);
    }
  }

  static String encode(Instant createdAt, Long id) {
    Objects.requireNonNull(createdAt, "createdAt");
    Objects.requireNonNull(id, "id");
    return createdAt.toEpochMilli() + ":" + id;
  }

  @Nullable Instant createdAt() {
    return createdAt;
  }

  @Nullable Long id() {
    return id;
  }
}
