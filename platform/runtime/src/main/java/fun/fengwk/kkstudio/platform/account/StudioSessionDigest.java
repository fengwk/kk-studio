package fun.fengwk.kkstudio.platform.account;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/** Canonical lowercase hexadecimal SHA-256 digest of a Studio session token. */
public record StudioSessionDigest(String value) {

  private static final Pattern FORMAT = Pattern.compile("[0-9a-f]{64}");

  @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
  public StudioSessionDigest {
    Objects.requireNonNull(value, "value");
    if (!FORMAT.matcher(value).matches()) {
      throw new IllegalArgumentException(
          "Studio session digest must be a lowercase SHA-256 digest");
    }
  }

  /** Stable non-secret identifier derived from the stored token digest. */
  public UUID loginSessionId() {
    return loginSessionId(HexFormat.of().parseHex(value));
  }

  static UUID loginSessionId(byte[] tokenHash) {
    return UUID.nameUUIDFromBytes(tokenHash);
  }

  @Override
  @JsonValue
  public String value() {
    return value;
  }

  @Override
  public String toString() {
    return "StudioSessionDigest[redacted]";
  }
}
