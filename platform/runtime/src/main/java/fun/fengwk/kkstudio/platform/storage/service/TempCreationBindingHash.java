package fun.fengwk.kkstudio.platform.storage.service;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/** Canonical key binding used for Temp uploads before the destination Session exists. */
public final class TempCreationBindingHash {
  private TempCreationBindingHash() {}

  /**
   * Hashes the Actor UUID and space UUID as their 16 network-order bytes each, followed by the
   * canonical UUID Idempotency-Key's UTF-8 text. This is distinct from the full creation request
   * digest, which includes the eventual request contents.
   */
  public static String sha256(UUID actorId, UUID spaceId, UUID createKey) {
    byte[] key = createKey.toString().getBytes(StandardCharsets.UTF_8);
    ByteBuffer input = ByteBuffer.allocate(32 + key.length);
    putUuid(input, actorId);
    putUuid(input, spaceId);
    input.put(key);
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.array()));
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  private static void putUuid(ByteBuffer buffer, UUID value) {
    buffer.putLong(value.getMostSignificantBits());
    buffer.putLong(value.getLeastSignificantBits());
  }
}
