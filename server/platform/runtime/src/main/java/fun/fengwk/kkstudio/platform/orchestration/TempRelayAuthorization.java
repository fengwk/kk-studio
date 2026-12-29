package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Asset;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.ArchiveSource;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Reference;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Registration;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Snapshot;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptService;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
  private final HarnessPlacementQuery placements;
  private final ObjectProvider<ThreadWorkspaces> threadWorkspaces;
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
      HarnessPlacementQuery placements,
      ObjectProvider<ThreadWorkspaces> threadWorkspaces,
      Clock clock,
      PlatformTransactionManager transactions) {
    this.access = access;
    this.relations = relations;
    this.writes = new TransactionTemplate(transactions);
    this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.receipts = receipts;
    this.placements = placements;
    this.threadWorkspaces = threadWorkspaces;
    this.clock = clock;
  }

  public UploadGrant authorizeUpload(
      UUID actor,
      UUID space,
      Daemon currentTarget,
      String cwd,
      @Nullable UUID sessionId,
      @Nullable UUID threadId,
      @Nullable String creationKeyHash,
      UUID operationId) {
    if (cwd == null
        || cwd.getBytes(StandardCharsets.UTF_8).length > 2048
        || cwd.codePoints().anyMatch(Character::isISOControl)
        || (!cwd.startsWith("/") && !WINDOWS_ABSOLUTE.matcher(cwd).matches())) {
      throw DomainException.validation("cwd", "Expected an absolute host directory");
    }
    Binding binding;
    if (sessionId != null) {
      if (threadId == null || creationKeyHash != null) {
        throw new IllegalArgumentException("Existing uploads require sessionId and threadId only");
      }
      Placement visible = access.visiblePlacement(actor, sessionId).orElse(null);
      if (!access.canUploadTemp(actor, currentTarget.environmentId(), space)
          || visible == null
          || !space.equals(visible.spaceId())
          || !currentTarget.environmentId().equals(visible.environmentId())) {
        throw denied();
      }
      binding =
          threadBinding(
              placements,
              threadWorkspaces,
              actor,
              space,
              sessionId,
              threadId,
              currentTarget.environmentId(),
              cwd);
    } else {
      if (threadId != null || creationKeyHash == null) {
        throw new IllegalArgumentException("Creation uploads require createKey only");
      }
      binding =
          new Binding(
              actor, space, null, null, creationKeyHash, currentTarget.environmentId(), cwd);
      if (!access.canUploadTemp(actor, currentTarget.environmentId(), space)) {
        throw denied();
      }
    }
    return new UploadGrant(binding, currentTarget, operationId);
  }

  /** Resolves internal children to their public root and verifies the root's actual directory. */
  static Binding threadBinding(
      HarnessPlacementQuery placements,
      ObjectProvider<ThreadWorkspaces> threadWorkspaces,
      UUID actor,
      UUID space,
      UUID sessionId,
      UUID threadId,
      UUID environmentId,
      String cwd) {
    ThreadWorkspaces workspaces = threadWorkspaces.getIfAvailable();
    if (workspaces == null) {
      throw denied();
    }
    UUID rootId =
        placements.threadRoots(List.of(threadId)).stream()
            .filter(root -> sessionId.equals(root.sessionId()) && root.kind() == ThreadKind.USER)
            .map(HarnessPlacementQuery.ThreadRoot::rootId)
            .distinct()
            .findFirst()
            .orElseThrow(TempRelayAuthorization::denied);
    Directory directory =
        workspaces
            .find(rootId)
            .filter(dir -> sessionId.equals(dir.sessionId()))
            .orElseThrow(TempRelayAuthorization::denied);
    if (!directory.environmentId().equals(environmentId) || !directory.cwd().equals(cwd)) {
      throw denied();
    }
    return new Binding(
        actor, space, sessionId, rootId, null, directory.environmentId(), directory.cwd());
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Reference authorizeRead(UUID actor, UUID space, UUID receiptId) {
    Snapshot snapshot = authorizeSnapshot(actor, space, receiptId);
    return receipts.activeReference(snapshot);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ArchiveSource authorizeArchive(UUID actor, UUID space, UUID sessionId, UUID receiptId) {
    Snapshot snapshot = authorizeSnapshot(actor, space, receiptId);
    return receipts.archiveSource(snapshot, sessionId);
  }

  private Snapshot authorizeSnapshot(UUID actor, UUID space, UUID receiptId) {
    Snapshot snapshot = receipts.requireSnapshot(receiptId);
    Binding binding = snapshot.receipt().registration().binding();
    if (!binding.spaceId().equals(space)
        || !access.canUseEnv(actor, binding.environmentId(), space)) {
      throw DomainException.forbidden(
          "TEMP_RECEIPT_READ_FORBIDDEN", "Temp entry is not accessible in this space");
    }
    return snapshot;
  }

  /** Canonical pre-session creation binding digest. */
  public static String creationKeyHash(UUID actorId, UUID spaceId, UUID createKey) {
    byte[] key = createKey.toString().getBytes(StandardCharsets.UTF_8);
    ByteBuffer input = ByteBuffer.allocate(32 + key.length);
    putUuid(input, actorId);
    putUuid(input, spaceId);
    input.put(key);
    return Sha256.hex(input.array());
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
              if (binding.targetSessionId() != null
                  && (!matchesSessionPlacement(
                          relations
                              .lockPlacement(binding.spaceId(), binding.targetSessionId())
                              .orElse(null),
                          binding)
                      || !binding.equals(
                          threadBinding(
                              placements,
                              threadWorkspaces,
                              binding.userId(),
                              binding.spaceId(),
                              binding.targetSessionId(),
                              binding.targetThreadId(),
                              binding.environmentId(),
                              binding.cwd())))) {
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

  private static boolean matchesSessionPlacement(Placement placement, Binding binding) {
    return placement != null
        && binding.spaceId().equals(placement.spaceId())
        && binding.environmentId().equals(placement.environmentId());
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
      String targetRef =
          binding.targetSessionId() == null
              ? "creation\0" + binding.creationKeyHash()
              : "thread\0" + binding.targetSessionId() + "\0" + binding.targetThreadId();
      String scope =
          String.join(
              "\0",
              "kk-studio/temp-upload/2",
              binding.userId().toString(),
              binding.spaceId().toString(),
              binding.environmentId().toString(),
              binding.cwd(),
              targetRef,
              operationId.toString());
      return Sha256.hex(scope);
    }
  }
}
