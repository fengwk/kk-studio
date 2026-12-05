package fun.fengwk.kkstudio.platform.catalog.model;

import java.util.Objects;
import java.util.UUID;

/** Stable owner-scoped identity encoded in frozen Harness model and group name fields. */
public record FrozenModelIdentity(UUID ownerUserId, UUID assetId) {

  private static final char SEPARATOR = ':';

  public FrozenModelIdentity {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Objects.requireNonNull(assetId, "assetId");
  }

  /**
   * Encodes the owner and asset UUIDs in canonical form without relying on mutable catalog names.
   */
  public String encode() {
    return ownerUserId + String.valueOf(SEPARATOR) + assetId;
  }

  /** Decodes only the canonical representation emitted by {@link #encode()}. */
  public static FrozenModelIdentity decode(String value) {
    if (value == null) {
      throw new IllegalArgumentException("frozen model identity is required");
    }
    int separator = value.indexOf(SEPARATOR);
    if (separator <= 0 || separator != value.lastIndexOf(SEPARATOR)) {
      throw new IllegalArgumentException("invalid frozen model identity");
    }
    try {
      FrozenModelIdentity identity =
          new FrozenModelIdentity(
              UUID.fromString(value.substring(0, separator)),
              UUID.fromString(value.substring(separator + 1)));
      if (!identity.encode().equals(value)) {
        throw new IllegalArgumentException("invalid frozen model identity");
      }
      return identity;
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException("invalid frozen model identity", error);
    }
  }
}
