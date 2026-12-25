package fun.fengwk.kkstudio.common.id;

import java.util.Objects;
import java.util.UUID;

/** Canonical UUID 文本解析：要求与 {@code UUID.toString()} 往返一致。 */
public final class Uuids {

  private Uuids() {}

  /** 解析 canonical UUID（{@code UUID.fromString} 往返一致）。 */
  public static UUID parseCanonical(String value, String field) {
    Objects.requireNonNull(field, "field");
    if (value == null) {
      throw new IllegalArgumentException(field + " must not be null");
    }
    UUID parsed = parseCanonicalOrNull(value);
    if (parsed != null) {
      return parsed;
    }
    throw invalidCanonical(value, field);
  }

  /** 解析 canonical UUID（{@code UUID.fromString} 往返一致）；null、无法解析或非规范写法返回 null。 */
  public static UUID parseCanonicalOrNull(String value) {
    if (value == null) {
      return null;
    }
    try {
      UUID parsed = UUID.fromString(value);
      return parsed.toString().equals(value) ? parsed : null;
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  private static IllegalArgumentException invalidCanonical(String value, String field) {
    try {
      UUID.fromString(value);
    } catch (IllegalArgumentException error) {
      return new IllegalArgumentException(field + " must be a canonical UUID: " + value, error);
    }
    return new IllegalArgumentException(field + " must be a canonical UUID: " + value);
  }
}
