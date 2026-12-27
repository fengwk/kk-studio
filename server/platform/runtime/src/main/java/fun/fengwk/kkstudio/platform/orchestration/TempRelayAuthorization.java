package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Asset;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Reference;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Registration;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptService;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** Studio's product authorization and Storage port for managed Temp relay grants. */
@Component
public class TempRelayAuthorization {
  private static final Pattern WINDOWS_ABSOLUTE =
      Pattern.compile("(?:[A-Za-z]:[/\\\\]|\\\\\\\\).*", Pattern.DOTALL);
  private final SpaceAccess access;
  private final SpaceRelations relations;
  private final TransactionTemplate writes;
  private final TempUploadReceiptService receipts;
  private final Clock clock;
  private final ConcurrentHashMap<UploadKey, PendingUpload> pendingUploads =
      new ConcurrentHashMap<>();
  private static final Duration UPLOAD_GRANT_RETENTION = Duration.ofMinutes(10);

  private record UploadKey(
      UUID environmentId, UUID instanceId, UUID generation, UUID operationId) {}

  private record PendingUpload(UploadGrant grant, Instant expiresAt) {}

  public TempRelayAuthorization(
      SpaceAccess access,
      SpaceRelations relations,
      TempUploadReceiptService receipts,
      Clock clock,
      PlatformTransactionManager transactions) {
    this.access = access;
    this.relations = relations;
    this.writes = new TransactionTemplate(transactions);
    this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.receipts = receipts;
    this.clock = clock;
  }

  public UploadGrant authorizeUpload(
      UUID actor,
      UUID space,
      Daemon currentTarget,
      String cwd,
      @Nullable UUID session,
      @Nullable String creationKeyHash,
      UUID operationId) {
    if (cwd == null
        || cwd.getBytes(StandardCharsets.UTF_8).length > 2048
        || cwd.codePoints().anyMatch(Character::isISOControl)
        || (!cwd.startsWith("/") && !WINDOWS_ABSOLUTE.matcher(cwd).matches())) {
      throw DomainException.validation("cwd", "Expected an absolute host directory");
    }
    Binding binding =
        new Binding(actor, space, session, creationKeyHash, currentTarget.environmentId(), cwd);
    if (!access.canUploadTemp(actor, currentTarget.environmentId(), space)
        || (session != null
            && !placement(binding).equals(access.visiblePlacement(actor, session).orElse(null)))) {
      throw denied();
    }
    return new UploadGrant(binding, currentTarget, operationId);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Reference authorizeRead(UUID actor, UUID space, UUID receiptId) {
    var receipt = receipts.requireReceipt(receiptId);
    Binding binding = receipt.registration().binding();
    if (!binding.spaceId().equals(space)
        || !access.canUseEnv(actor, binding.environmentId(), space)) {
      throw DomainException.forbidden(
          "TEMP_RECEIPT_READ_FORBIDDEN", "Temp entry is not accessible in this space");
    }
    return receipts.requireActiveReference(receiptId);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Reference authorizeArchive(UUID actor, UUID space, UUID sessionId, UUID receiptId) {
    authorizeRead(actor, space, receiptId);
    return receipts.requireArchiveSource(sessionId, receiptId);
  }

  /** Canonical pre-session creation binding digest. */
  public static String creationKeyHash(UUID actorId, UUID spaceId, UUID createKey) {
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

  /** Retain an authorized upload until publication registration or the grant lease expiry. */
  public void trackUpload(UploadGrant grant) {
    Instant now = clock.instant();
    pendingUploads.entrySet().removeIf(entry -> !entry.getValue().expiresAt().isAfter(now));
    pendingUploads.put(
        key(grant.target, grant.operationId),
        new PendingUpload(grant, now.plus(UPLOAD_GRANT_RETENTION)));
  }

  /** Register a publication by the authenticated Daemon route and its authorized operation ID. */
  public UUID register(Daemon authenticatedTarget, Publication publication) {
    UploadKey key = key(authenticatedTarget, publication.operationId());
    PendingUpload pending = pendingUploads.get(key);
    if (pending == null) {
      return null;
    }
    if (!pending.expiresAt().isAfter(clock.instant())) {
      pendingUploads.remove(key, pending);
      return null;
    }
    UploadGrant grant = pending.grant();
    if (!grant.target.equals(authenticatedTarget)) {
      throw denied();
    }
    var registration =
        new Registration(
            grant.binding,
            publication.entryId(),
            publication.name(),
            publication.mediaType(),
            publication.size(),
            publication.sha256(),
            publication.expiresAt());
    if (!registration.expiresAt().isAfter(clock.instant())
        || !registration.reference().relativePath().equals(publication.relativePath())) {
      throw denied();
    }
    UUID receipt =
        writes.execute(
            status -> {
              // Publication can arrive after a space was archived or a share was revoked.
              Binding binding = registration.binding();
              access.lockUse(
                  binding.userId(),
                  binding.spaceId(),
                  List.of(new Asset(AssetKind.ENVIRONMENT, binding.environmentId())),
                  false);
              if (binding.sessionId() != null
                  && !placement(binding)
                      .equals(
                          relations
                              .lockPlacement(binding.spaceId(), binding.sessionId())
                              .orElse(null))) {
                throw denied();
              }
              return receipts.register(registration);
            });
    pendingUploads.remove(key, pending);
    return receipt;
  }

  public void forgetUpload(Daemon target, UUID operationId) {
    pendingUploads.remove(key(target, operationId));
  }

  private static UploadKey key(Daemon target, UUID operationId) {
    return new UploadKey(
        target.environmentId(), target.instanceId(), target.generation(), operationId);
  }

  private static Placement placement(Binding binding) {
    return new Placement(binding.spaceId(), binding.environmentId(), binding.cwd());
  }

  private static DomainException denied() {
    return DomainException.forbidden(
        "TEMP_RELAY_DENIED", "Temp relay is not allowed for this target");
  }

  public record Publication(
      UUID operationId,
      UUID entryId,
      String name,
      String mediaType,
      long size,
      String sha256,
      String relativePath,
      Instant expiresAt) {}

  public static final class UploadGrant {
    private final Binding binding;
    private final Daemon target;
    private final UUID operationId;

    private UploadGrant(Binding binding, Daemon target, UUID operationId) {
      this.binding = binding;
      this.target = target;
      this.operationId = operationId;
    }

    public String cwd() {
      return binding.cwd();
    }

    /** Stable across grant renewal and host reconnect, isolated by the complete send binding. */
    public String operationKey() {
      String scope =
          String.join(
              "\0",
              "kk-studio/temp-upload/1",
              binding.userId().toString(),
              binding.spaceId().toString(),
              binding.environmentId().toString(),
              binding.cwd(),
              binding.sessionId() == null
                  ? binding.creationKeyHash()
                  : binding.sessionId().toString(),
              operationId.toString());
      try {
        return HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256")
                    .digest(scope.getBytes(StandardCharsets.UTF_8)));
      } catch (NoSuchAlgorithmException impossible) {
        throw new AssertionError(impossible);
      }
    }
  }
}
