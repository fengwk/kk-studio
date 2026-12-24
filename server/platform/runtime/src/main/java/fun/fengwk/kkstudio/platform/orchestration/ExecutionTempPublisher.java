package fun.fengwk.kkstudio.platform.orchestration;

import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/** Publishes execution-scoped content into the current execution's managed host Temp. */
@FunctionalInterface
public interface ExecutionTempPublisher {
  /**
   * Publishes a bounded stream under a plain filename and returns the host receipt.
   *
   * <p>Consumes exactly {@code size} bytes and verifies EOF and {@code sha256}. The caller retains
   * ownership of {@code content}; it is not closed by this method.
   */
  Publication publish(
      Execution execution,
      String filename,
      InputStream content,
      long size,
      String sha256,
      String mediaType);

  /** Publishes small in-memory content through the same managed relay as streamed content. */
  default Publication publish(Execution execution, String filename, byte[] content) {
    Objects.requireNonNull(content, "content");
    return publish(
        execution,
        filename,
        new ByteArrayInputStream(content),
        content.length,
        sha256(content),
        "application/octet-stream");
  }

  private static String sha256(byte[] content) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  /** Host-managed identity and absolute path of a published Temp file. */
  record Publication(UUID entryId, String filename, String path) {}
}
