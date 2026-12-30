package fun.fengwk.kkstudio.platform.temp;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/** Immutable publication facts and the Session that accepted the receipt, if consumed. */
public record TempUploadReceipt(
    Long id, Registration registration, Long consumedBySessionId, Long consumedByThreadId) {
  private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

  public boolean consumed() {
    return consumedBySessionId != null;
  }

  /** Original upload scope, independently derived again from the Actor and send target. */
  public record Binding(
      Long userId,
      Long spaceId,
      Long targetSessionId,
      Long targetThreadId,
      String creationKeyHash,
      Long environmentId,
      String cwd) {
    public Binding {
      requirePositive(userId, "userId");
      requirePositive(spaceId, "spaceId");
      requirePositive(environmentId, "environmentId");
      if (targetSessionId != null) {
        requirePositive(targetSessionId, "targetSessionId");
      }
      if (targetThreadId != null) {
        requirePositive(targetThreadId, "targetThreadId");
      }
      if ((targetSessionId == null) != (targetThreadId == null)
          || (targetSessionId != null) == (creationKeyHash != null)) {
        throw new IllegalArgumentException(
            "either target session and public thread IDs or creation key hash is required");
      }
      if (creationKeyHash != null) {
        requireHash(creationKeyHash);
      }
      requireText(cwd, Integer.MAX_VALUE, "cwd");
    }
  }

  public record Registration(
      Binding binding,
      UUID managedEntryId,
      String filename,
      String mediaType,
      long sizeBytes,
      String sha256,
      Instant expiresAt) {
    public Registration {
      Objects.requireNonNull(binding, "binding");
      Objects.requireNonNull(managedEntryId, "managedEntryId");
      requireText(filename, 512, "filename");
      if (filename.endsWith(".")
          || filename.endsWith(" ")
          || filename.equals(".gitignore")
          || filename.toLowerCase(Locale.ROOT).endsWith(".part")
          || filename.indexOf('/') >= 0
          || filename.indexOf('\\') >= 0
          || filename.indexOf(':') >= 0) {
        throw new IllegalArgumentException("filename must name a published managed entry");
      }
      requireText(mediaType, 256, "mediaType");
      if (sizeBytes < 0) {
        throw new IllegalArgumentException("sizeBytes must be nonnegative");
      }
      requireHash(sha256);
      // V1 stores millisecond timestamps; never extend the deadline supplied by the host.
      expiresAt = Objects.requireNonNull(expiresAt, "expiresAt").truncatedTo(ChronoUnit.MILLIS);
    }

    public Reference reference(UUID deploymentId) {
      Objects.requireNonNull(deploymentId, "deploymentId");
      String relativePath =
          ".kk-studio/temp/"
              + deploymentId
              + "/"
              + binding.environmentId()
              + "/"
              + managedEntryId
              + "/"
              + filename;
      return new Reference(
          managedEntryId,
          binding.environmentId(),
          binding.cwd(),
          relativePath,
          filename,
          mediaType,
          sizeBytes,
          sha256);
    }
  }

  public record Reference(
      UUID managedEntryId,
      Long environmentId,
      String cwd,
      String relativePath,
      String filename,
      String mediaType,
      long sizeBytes,
      String sha256) {}

  /** One database read paired with its SQL-sampled validity marker. */
  public record Snapshot(TempUploadReceipt receipt, boolean active) {}

  public record ArchiveSource(Reference reference, Long rootThreadId) {}

  private static void requirePositive(Long id, String field) {
    if (Objects.requireNonNull(id, field) <= 0) {
      throw new IllegalArgumentException(field + " must be positive");
    }
  }

  private static void requireHash(String value) {
    if (value == null || !SHA256.matcher(value).matches()) {
      throw new IllegalArgumentException("expected a lowercase SHA-256 digest");
    }
  }

  private static void requireText(String value, int maxLength, String field) {
    if (value == null
        || value.isBlank()
        || value.indexOf('\0') >= 0
        || value.codePointCount(0, value.length()) > maxLength) {
      throw new IllegalArgumentException("invalid " + field);
    }
  }
}
