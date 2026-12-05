package fun.fengwk.kkstudio.platform.cluster;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.BrowserSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Daemon;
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
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;

/** Studio's product authorization and Storage port for managed Temp relay grants. */
@Component
public final class TempRelayAuthorization {
  private static final Pattern WINDOWS_ABSOLUTE =
      Pattern.compile("(?:[A-Za-z]:[/\\\\]|\\\\\\\\).*", Pattern.DOTALL);
  private final ChatSpaceAccess access;
  private final TempUploadReceiptService receipts;
  private final Clock clock;

  public TempRelayAuthorization(
      ChatSpaceAccess access, TempUploadReceiptService receipts, Clock clock) {
    this.access = access;
    this.receipts = receipts;
    this.clock = clock;
  }

  public UploadGrant authorizeUpload(
      BrowserSource browser,
      UUID space,
      Daemon currentTarget,
      String cwd,
      @Nullable UUID session,
      @Nullable String createRequestHash,
      UUID operationId) {
    if (cwd == null
        || cwd.indexOf('\0') >= 0
        || (!cwd.startsWith("/") && !WINDOWS_ABSOLUTE.matcher(cwd).matches())) {
      throw DomainException.validation("cwd", "Expected an absolute host directory");
    }
    Binding binding =
        new Binding(
            browser.userId(),
            space,
            session,
            createRequestHash,
            currentTarget.environmentId(),
            cwd);
    if (!allowed(binding)) {
      throw denied();
    }
    return new UploadGrant(binding, currentTarget, operationId);
  }

  public Reference authorizeRead(BrowserSource browser, UUID space, UUID receiptId) {
    return receipts.authorizeRead(browser.userId(), space, receiptId);
  }

  /** Call only with a reserved upload grant resolved by ticket ref on a trusted control stream. */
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
