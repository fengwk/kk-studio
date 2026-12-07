package fun.fengwk.kkstudio.platform.daemon.relay;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** One node reserves each issued ticket for at most one carrier. The responder consumes AUTH. */
public final class RelayTickets {
  private static final Duration TTL = Duration.ofSeconds(30);
  private static final int MAX_PENDING = 4096;
  private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
  private static final SecureRandom RANDOM = new SecureRandom();
  private final Clock clock;
  private final Map<String, Grant> pending = new HashMap<>();
  private final Map<String, Grant> relocated = new HashMap<>();

  public RelayTickets(Clock clock) {
    this.clock = Objects.requireNonNull(clock);
  }

  public enum Operation {
    FILE,
    EXEC
  }

  /** Identity read from the current READY lease and proved by the outer Noise session. */
  public record Daemon(UUID environmentId, UUID instanceId, UUID generation, String publicKey) {
    public Daemon {
      Objects.requireNonNull(environmentId);
      Objects.requireNonNull(instanceId);
      Objects.requireNonNull(generation);
      requireKey(publicKey);
    }
  }

  public sealed interface Source permits BrowserSource, DaemonSource {}

  public record BrowserSource(UUID userId, UUID connectionId) implements Source {}

  public record DaemonSource(Daemon daemon, UUID executionId) implements Source {}

  public record Issued(String ticket, String ticketRef, Daemon target) {}

  /** Execution metadata authorized by Studio and carried only with an EXEC grant. */
  public record ExecScope(
      UUID executionId,
      UUID turnId,
      UUID operationId,
      String workdir,
      boolean statusOnly,
      long startBefore) {
    public ExecScope {
      Objects.requireNonNull(executionId);
      Objects.requireNonNull(turnId);
      Objects.requireNonNull(operationId);
      Objects.requireNonNull(workdir);
      if (statusOnly
          ? !workdir.isEmpty() || startBefore != 0
          : workdir.isBlank() || startBefore <= 0) {
        throw new IllegalArgumentException("Invalid exec grant mode");
      }
    }
  }

  /** Trusted FILE authorization for one endpoint of an Environment copy operation. */
  public record CopyScope(
      UUID executionId,
      UUID turnId,
      UUID operationId,
      String mode,
      String path,
      UUID endpointId,
      UUID otherEndpointId) {
    public CopyScope {
      Objects.requireNonNull(executionId);
      Objects.requireNonNull(turnId);
      Objects.requireNonNull(operationId);
      Objects.requireNonNull(mode);
      Objects.requireNonNull(path);
      Objects.requireNonNull(endpointId);
      Objects.requireNonNull(otherEndpointId);
      if (endpointId.equals(otherEndpointId)) {
        throw new IllegalArgumentException("Copy endpoints must be distinct");
      }
      if (!mode.equals("read") && !mode.equals("upload") && !mode.equals("status")) {
        throw new IllegalArgumentException("Invalid copy grant mode");
      }
      if (mode.equals("status") ? !path.isEmpty() : path.isBlank()) {
        throw new IllegalArgumentException("Invalid copy grant path");
      }
    }
  }

  /** Browser file intent before Studio turns a create key into a trusted internal binding hash. */
  public record BrowserFileIntent(
      UUID operationId, String cwd, UUID sessionId, UUID createKey, UUID receiptId) {
    public BrowserFileIntent {
      if (receiptId != null) {
        if (operationId != null || cwd != null || sessionId != null || createKey != null) {
          throw new IllegalArgumentException("Read authorization must only name a receipt");
        }
      } else if (operationId == null || cwd == null || (sessionId == null) == (createKey == null)) {
        throw new IllegalArgumentException(
            "Upload authorization requires an operation and placement");
      }
    }
  }

  /** Browser file intent, frozen into the one-use grant after Studio has authorized it. */
  public record FileIntent(
      UUID operationId, String cwd, UUID sessionId, String createRequestHash, UUID receiptId) {
    public FileIntent {
      if (receiptId != null) {
        if (operationId != null || cwd != null || sessionId != null || createRequestHash != null) {
          throw new IllegalArgumentException("Read authorization must only name a receipt");
        }
      } else if (operationId == null
          || cwd == null
          || (sessionId == null) == (createRequestHash == null)) {
        throw new IllegalArgumentException(
            "Upload authorization requires an operation and placement");
      }
    }
  }

  public record Grant(
      String ticketRef,
      Source source,
      UUID userId,
      UUID spaceId,
      String sourceKey,
      Daemon target,
      Operation operation,
      long expiresAt,
      FileIntent file,
      ExecScope execScope,
      CopyScope copyScope,
      boolean replaceable) {}

  /**
   * Called only after resolving the authenticated user or execution and checking use eligibility.
   */
  public synchronized Issued issue(
      Source source,
      UUID userId,
      UUID spaceId,
      String sourceKey,
      Daemon target,
      Operation operation,
      FileIntent file) {
    if (operation != Operation.FILE) {
      throw new IllegalArgumentException("EXEC relay grants require an explicit execution scope");
    }
    return issueScoped(
        source,
        userId,
        spaceId,
        sourceKey,
        target,
        operation,
        file,
        null,
        null,
        expiresAt(),
        false);
  }

  /** Issues an EXEC ticket only with Studio-authorized execution metadata. */
  public synchronized Issued issueExec(
      DaemonSource source,
      UUID userId,
      UUID spaceId,
      String sourceKey,
      Daemon target,
      ExecScope execScope) {
    Objects.requireNonNull(execScope, "execScope");
    return issueScoped(
        source,
        userId,
        spaceId,
        sourceKey,
        target,
        Operation.EXEC,
        null,
        execScope,
        null,
        expiresAt(),
        true);
  }

  /** Issues a daemon FILE ticket carrying an authorized copy scope, never a browser file intent. */
  public synchronized Issued issueCopy(
      DaemonSource source,
      UUID userId,
      UUID spaceId,
      String sourceKey,
      Daemon target,
      CopyScope copyScope) {
    Objects.requireNonNull(copyScope, "copyScope");
    return issueScoped(
        source,
        userId,
        spaceId,
        sourceKey,
        target,
        Operation.FILE,
        null,
        null,
        copyScope,
        expiresAt(),
        true);
  }

  private Issued issueScoped(
      Source source,
      UUID userId,
      UUID spaceId,
      String sourceKey,
      Daemon target,
      Operation operation,
      FileIntent file,
      ExecScope execScope,
      CopyScope copyScope,
      long expiresAt,
      boolean replaceable) {
    requireKey(sourceKey);
    Objects.requireNonNull(target);
    Objects.requireNonNull(userId);
    Objects.requireNonNull(operation);
    if ((operation == Operation.EXEC) != (execScope != null)
        || (operation == Operation.EXEC && file != null)
        || (copyScope != null && (operation != Operation.FILE || file != null))) {
      throw new IllegalArgumentException("Relay operation scope mismatch");
    }
    switch (source) {
      case BrowserSource browser -> {
        if (!browser.userId().equals(userId)
            || operation != Operation.FILE
            || file == null
            || copyScope != null
            || spaceId == null) {
          throw new IllegalArgumentException("Invalid browser relay grant");
        }
      }
      case DaemonSource daemon -> {
        if ((operation == Operation.EXEC && (file != null || copyScope != null))
            || (operation == Operation.FILE && (file != null) == (copyScope != null))
            || !daemon.daemon().publicKey().equals(sourceKey)
            || daemon.daemon().environmentId().equals(target.environmentId())
            || (operation == Operation.EXEC
                && (daemon.executionId() == null
                    || !daemon.executionId().equals(execScope.executionId())))
            || (copyScope != null
                && (daemon.executionId() == null
                    || !daemon.executionId().equals(copyScope.executionId())
                    || !copyScope.endpointId().equals(target.environmentId())))) {
          throw new IllegalArgumentException("Invalid daemon relay grant");
        }
      }
    }
    long now = clock.millis();
    pending.values().removeIf(grant -> grant.expiresAt() <= now);
    if (pending.size() >= MAX_PENDING) {
      throw new IllegalStateException("Too many pending relay grants");
    }
    byte[] secret = new byte[32];
    RANDOM.nextBytes(secret);
    String reference = digest(secret);
    pending.put(
        reference,
        new Grant(
            reference,
            source,
            userId,
            spaceId,
            sourceKey,
            target,
            operation,
            expiresAt,
            file,
            execScope,
            copyScope,
            replaceable));
    return new Issued(ENCODER.encodeToString(secret), reference, target);
  }

  /** No secret is submitted here. Mismatched OPENs cannot reserve a rightful initiator's grant. */
  public synchronized Grant reserve(String reference, UUID environmentId, Source source) {
    Grant grant = pending.get(reference);
    if (grant == null
        || grant.expiresAt() <= clock.millis()
        || !grant.target().environmentId().equals(environmentId)
        || !sameConnection(grant.source(), source)) {
      return null;
    }
    pending.remove(reference);
    return grant;
  }

  private long expiresAt() {
    return clock.millis() + TTL.toMillis();
  }

  /** Called only for a reserved carrier that was rejected before any downstream acceptance. */
  public synchronized void markRelocated(Grant grant) {
    long now = clock.millis();
    if (!grant.replaceable() || grant.expiresAt() <= now) {
      return;
    }
    relocated.values().removeIf(previous -> previous.expiresAt() <= now);
    if (relocated.size() < MAX_PENDING) {
      relocated.put(grant.ticketRef(), grant);
    }
  }

  public synchronized Grant takeRelocated(
      String reference, DaemonSource source, Operation operation) {
    Grant previous = relocated.get(reference);
    if (previous == null
        || previous.expiresAt() <= clock.millis()
        || previous.operation() != operation
        || !previous.source().equals(source)) {
      return null;
    }
    relocated.remove(reference);
    return previous;
  }

  /** Reissue exactly the original scope and expiry, with a new target pin and secret. */
  public synchronized Issued replace(Grant previous, Daemon target) {
    if (previous.expiresAt() <= clock.millis()
        || !previous.target().environmentId().equals(target.environmentId())
        || previous.target().equals(target)) {
      return null;
    }
    return issueScoped(
        previous.source(),
        previous.userId(),
        previous.spaceId(),
        previous.sourceKey(),
        target,
        previous.operation(),
        previous.file(),
        previous.execScope(),
        previous.copyScope(),
        previous.expiresAt(),
        false);
  }

  public static boolean sameConnection(Source issued, Source opened) {
    return switch (issued) {
      case BrowserSource browser -> browser.equals(opened);
      case DaemonSource daemon -> opened instanceof DaemonSource current
          && daemon.daemon().equals(current.daemon());
    };
  }

  public static String encode(byte[] bytes) {
    return ENCODER.encodeToString(bytes);
  }

  private static void requireKey(String key) {
    byte[] bytes = Base64.getUrlDecoder().decode(key);
    if (bytes.length != 32 || !ENCODER.encodeToString(bytes).equals(key)) {
      throw new IllegalArgumentException("Invalid relay public key");
    }
  }

  private static String digest(byte[] secret) {
    try {
      return ENCODER.encodeToString(MessageDigest.getInstance("SHA-256").digest(secret));
    } catch (NoSuchAlgorithmException unexpected) {
      throw new AssertionError(unexpected);
    }
  }
}
