package fun.fengwk.kkstudio.platform.cluster;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.storage.service.TempUploadReceiptService;
import fun.fengwk.kkstudio.platform.storage.service.model.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.storage.service.model.TempUploadReceipt.Reference;
import fun.fengwk.kkstudio.platform.storage.service.model.TempUploadReceipt.Registration;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** Studio's product authorization and Storage port for managed Temp relay grants. */
@Component
public final class TempRelayAuthorization {
  private static final Pattern WINDOWS_ABSOLUTE =
      Pattern.compile("(?:[A-Za-z]:[/\\\\]|\\\\\\\\).*", Pattern.DOTALL);
  private final ChatSpaceAccess access;
  private final TempUploadReceiptService receipts;
  private final Clock clock;
  private final ConcurrentHashMap<UploadKey, PendingUpload> pendingUploads =
      new ConcurrentHashMap<>();
  private static final Duration UPLOAD_GRANT_RETENTION = Duration.ofMinutes(10);

  private record UploadKey(
      UUID environmentId, UUID instanceId, UUID generation, UUID operationId) {}

  private record PendingUpload(UploadGrant grant, Instant expiresAt) {}

  public TempRelayAuthorization(
      ChatSpaceAccess access, TempUploadReceiptService receipts, Clock clock) {
    this.access = access;
    this.receipts = receipts;
    this.clock = clock;
  }

  public UploadGrant authorizeUpload(
      UUID actor,
      UUID space,
      Daemon currentTarget,
      String cwd,
      @Nullable UUID session,
      @Nullable String createRequestHash,
      UUID operationId) {
    if (cwd == null
        || cwd.getBytes(StandardCharsets.UTF_8).length > 2048
        || cwd.codePoints().anyMatch(Character::isISOControl)
        || (!cwd.startsWith("/") && !WINDOWS_ABSOLUTE.matcher(cwd).matches())) {
      throw DomainException.validation("cwd", "Expected an absolute host directory");
    }
    Binding binding =
        new Binding(actor, space, session, createRequestHash, currentTarget.environmentId(), cwd);
    if (!allowed(binding)) {
      throw denied();
    }
    return new UploadGrant(binding, currentTarget, operationId);
  }

  public Reference authorizeRead(UUID actor, UUID space, UUID receiptId) {
    return receipts.authorizeRead(actor, space, receiptId);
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
    UUID receipt = register(pending.grant(), authenticatedTarget, publication);
    if (receipt != null) {
      pendingUploads.remove(key, pending);
    }
    return receipt;
  }

  /** Validate a publication against a grant obtained from the trusted control-plane registry. */
  public UUID register(UploadGrant grant, Daemon authenticatedTarget, Publication publication) {
    if (!grant.target.equals(authenticatedTarget)
        || !grant.operationId.equals(publication.operationId())
        || !allowed(grant.binding)) {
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
    return receipts.register(registration);
  }

  public void forgetUpload(Daemon target, UUID operationId) {
    pendingUploads.remove(key(target, operationId));
  }

  private static UploadKey key(Daemon target, UUID operationId) {
    return new UploadKey(
        target.environmentId(), target.instanceId(), target.generation(), operationId);
  }

  private boolean allowed(Binding binding) {
    return access.canUseEnv(binding.userId(), binding.environmentId(), binding.chatSpaceId())
        && (binding.harnessSessionId() == null
            || access
                .visiblePlacement(binding.userId(), ItemKind.SESSION, binding.harnessSessionId())
                .filter(
                    placement ->
                        binding.chatSpaceId().equals(placement.spaceId())
                            && binding.environmentId().equals(placement.environmentId())
                            && binding.cwd().equals(placement.cwd()))
                .isPresent());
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

    public UUID operationId() {
      return operationId;
    }

    public String cwd() {
      return binding.cwd();
    }

    /** Stable across one-use tickets and host reconnect, isolated by the complete send binding. */
    public String operationKey() {
      String scope =
          String.join(
              "\0",
              "kk-studio/temp-upload/1",
              binding.userId().toString(),
              binding.chatSpaceId().toString(),
              binding.environmentId().toString(),
              binding.cwd(),
              binding.harnessSessionId() == null
                  ? binding.createRequestHash()
                  : binding.harnessSessionId().toString(),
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
