package fun.fengwk.kkstudio.platform.orchestration.relay;

import com.google.protobuf.ByteString;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileReadGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileStreamGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileUploadGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.BrowserSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.orchestration.BrowserGrants;
import fun.fengwk.kkstudio.platform.orchestration.RelayGrants;
import fun.fengwk.kkstudio.platform.orchestration.TempRelayAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.TempRelayAuthorization.UploadGrant;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** Issues browser file stream grants on the node that owns the target Daemon. */
@Slf4j
public final class FileGrants {
  public record Result(
      Long environmentId, String daemonInstanceId, String daemonPublicKey, P2p p2p) {}

  public record P2p(List<String> stunUrls) {}

  public record Request(
      Long environmentId,
      UUID operationId,
      String cwd,
      Long sessionId,
      Long threadId,
      UUID createKey,
      Long receiptId) {}

  private record FileTarget(Long environmentId, UUID managedEntryId) {}

  private record FileKey(EnvironmentId environmentId, String instanceId, GrantKey grant) {}

  private record HolderKey(Long userId, Long loginSessionId, UUID holderId) {}

  private record HolderRoute(EnvironmentId environmentId, String instanceId, UUID nodeInstanceId) {}

  public record HolderRequest(
      Long environmentId,
      String daemonInstanceId,
      Long userId,
      Long loginSessionId,
      UUID holderId) {}

  private record Metadata(
      HolderKey connection,
      Long spaceId,
      Daemon daemon,
      Request request,
      DaemonGrantRegistry.Owner owner,
      long lastActivity,
      Long absentSince) {
    Metadata absent(long now) {
      return new Metadata(connection, spaceId, daemon, request, owner, lastActivity, now);
    }
  }

  public record IssueRequest(
      Long userId,
      Long loginSessionId,
      UUID holderId,
      Long spaceId,
      String publicKey,
      Request request) {}

  private static final Duration RPC_TIMEOUT = Duration.ofSeconds(15);
  private static final long HOLDER_ABSENT_NANOS = Duration.ofSeconds(125).toNanos();
  private static final long GRANT_LEASE_NANOS = Duration.ofMinutes(10).toNanos();
  private static final NodeRpc.Procedure<IssueRequest, Result> ISSUE_FILE_GRANT =
      new NodeRpc.Procedure<>(
          "daemon-file-grant.issue", IssueRequest.class, Result.class, 16_384, 16_384);
  private static final NodeRpc.Procedure<HolderRequest, Boolean> HOLDER_ABSENT =
      new NodeRpc.Procedure<>(
          "daemon-file-grant.holder-absent", HolderRequest.class, Boolean.class, 1024, 16);

  private final RelayGrants routes;
  private final EnvironmentOwnerRoutes clusterNodes;
  private final NodeRpc rpc;
  private final TempRelayAuthorization authorization;
  private final BrowserGrants browserGrants;
  private final EnvironmentDaemonServer daemonServer;
  private final SystemSettingsSnapshot settings;
  private final Map<FileKey, Metadata> metadata = new ConcurrentHashMap<>();
  private final Map<HolderKey, Set<HolderRoute>> holderRoutes = new ConcurrentHashMap<>();
  private final ScheduledExecutorService lifecycleWorker;
  private boolean recheckQueued;
  private Long pendingEnvironment;
  private final Map<DaemonGrantRegistry, Boolean> observedRegistries = new ConcurrentHashMap<>();
  private final ReentrantLock lock = new ReentrantLock();
  // 让元数据写入与注册表的在场状态保持一致；持有期间不等待 Daemon 确认。
  private final ReentrantLock presenceLock = new ReentrantLock();

  @Autowired
  public FileGrants(
      RelayGrants routes,
      EnvironmentOwnerRoutes clusterNodes,
      NodeRpc rpc,
      TempRelayAuthorization authorization,
      BrowserGrants browserGrants,
      EnvironmentDaemonServer daemonServer,
      SystemSettingsSnapshot settings,
      NotificationBus notifications) {
    this(
        routes,
        clusterNodes,
        rpc,
        authorization,
        browserGrants,
        daemonServer,
        settings,
        notifications,
        Executors.newSingleThreadScheduledExecutor(
            task -> Thread.ofPlatform().daemon().name("file-grant-lifecycle").unstarted(task)));
  }

  FileGrants(
      RelayGrants routes,
      EnvironmentOwnerRoutes clusterNodes,
      NodeRpc rpc,
      TempRelayAuthorization authorization,
      BrowserGrants browserGrants,
      EnvironmentDaemonServer daemonServer,
      SystemSettingsSnapshot settings,
      NotificationBus notifications,
      ScheduledExecutorService lifecycleWorker) {
    this(
        routes,
        clusterNodes,
        rpc,
        authorization,
        browserGrants,
        daemonServer,
        settings,
        notifications,
        lifecycleWorker,
        Duration.ofSeconds(30));
  }

  FileGrants(
      RelayGrants routes,
      EnvironmentOwnerRoutes clusterNodes,
      NodeRpc rpc,
      TempRelayAuthorization authorization,
      BrowserGrants browserGrants,
      EnvironmentDaemonServer daemonServer,
      SystemSettingsSnapshot settings,
      NotificationBus notifications,
      ScheduledExecutorService lifecycleWorker,
      Duration reconcileInterval) {
    this.routes = routes;
    this.clusterNodes = clusterNodes;
    this.rpc = rpc;
    this.authorization = authorization;
    this.browserGrants = browserGrants;
    rpc.register(ISSUE_FILE_GRANT, this::issueOnOwner);
    rpc.register(HOLDER_ABSENT, this::holderAbsent);
    this.daemonServer = daemonServer;
    this.settings = settings;
    this.lifecycleWorker = lifecycleWorker;
    Objects.requireNonNull(reconcileInterval, "reconcileInterval");
    lifecycleWorker.scheduleWithFixedDelay(
        this::reconcileFileGrants,
        reconcileInterval.toMillis(),
        reconcileInterval.toMillis(),
        TimeUnit.MILLISECONDS);
    notifications.subscribe(
        "chat_space_access", ignored -> requestRecheck(null), () -> requestRecheck(null));
    notifications.subscribe(
        "environment_deleted", this::recheckArchived, () -> requestRecheck(null));
  }

  public Result issueSource(
      Long userId, UUID holderId, Long space, String publicKey, Request request) {
    Objects.requireNonNull(request, "request");
    return issueInternal(
        new BrowserSource(userId, holderId),
        null,
        space,
        request.environmentId(),
        publicKey,
        request);
  }

  public Result issue(
      BrowserSource source,
      Long loginSessionId,
      Long space,
      Long requestedEnvironment,
      String publicKey,
      Request request) {
    if (loginSessionId == null) {
      throw DomainException.forbidden("TEMP_RELAY_DENIED", "Browser login is required");
    }
    return issueInternal(source, loginSessionId, space, requestedEnvironment, publicKey, request);
  }

  private Result issueInternal(
      BrowserSource source,
      Long loginSessionId,
      Long space,
      Long requestedEnvironment,
      String publicKey,
      Request request) {
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(space, "space");
    Objects.requireNonNull(request, "request");
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("File grant issuance must run outside a transaction scope");
    }
    var connection = new HolderKey(source.userId(), loginSessionId, source.connectionId());
    // Disconnect can race the owner RPC/ACK. Do not recreate a detached browser route set.
    Set<HolderRoute> connected =
        loginSessionId == null
            ? null
            : holderRoutes.computeIfAbsent(connection, ignored -> ConcurrentHashMap.newKeySet());
    FileTarget fileTarget = resolveTarget(source.userId(), space, requestedEnvironment, request);
    Long environmentId = fileTarget.environmentId();
    ClusterOwnerRoute ownerRoute =
        clusterNodes
            .route(new EnvironmentId(environmentId))
            .orElseThrow(
                () ->
                    DomainException.unavailable(
                        "ENVIRONMENT_OFFLINE", "Target Environment has no current READY owner"));
    IssueRequest rpcRequest =
        new IssueRequest(
            source.userId(), loginSessionId, source.connectionId(), space, publicKey, request);
    requireRequest(rpcRequest);
    final Result result;
    if (ownerRoute.local()) {
      result = issueOnOwner(rpcRequest, fileTarget);
    } else {
      try {
        result = rpc.call(ownerRoute.nodeInstanceId(), ISSUE_FILE_GRANT, rpcRequest, RPC_TIMEOUT);
      } catch (NodeRpc.Failure failure) {
        if ("TEMP_RELAY_DENIED".equals(failure.code())) {
          throw DomainException.forbidden(
              "TEMP_RELAY_DENIED", "Temp relay is not allowed for this target");
        }
        if ("ENVIRONMENT_OFFLINE".equals(failure.code())) {
          throw DomainException.unavailable("ENVIRONMENT_OFFLINE", "Target Environment is offline");
        }
        throw DomainException.unavailable(
            "DAEMON_GRANT_UNAVAILABLE", "Target Daemon grant could not be applied", failure);
      } catch (IOException failure) {
        throw DomainException.unavailable(
            "DAEMON_GRANT_UNAVAILABLE", "Target owner is unavailable", failure);
      }
    }
    var route =
        new HolderRoute(
            new EnvironmentId(environmentId),
            result.daemonInstanceId(),
            ownerRoute.nodeInstanceId());
    if (connected == null) {
      holderRoutes.computeIfAbsent(connection, ignored -> ConcurrentHashMap.newKeySet()).add(route);
    } else {
      connected.add(route);
      if (holderRoutes.get(connection) != connected) {
        notifyDisconnected(connection, Set.of(route));
      }
    }
    return result;
  }

  private Result issueOnOwner(UUID peer, IssueRequest request) throws IOException {
    try {
      requireRequest(request);
      return issueOnOwner(
          request,
          resolveTarget(
              request.userId(),
              request.spaceId(),
              request.request().environmentId(),
              request.request()));
    } catch (DomainException failure) {
      String code = failure.reason() == null ? failure.code().code() : failure.reason();
      throw new NodeRpc.Failure(code, failure.getMessage());
    }
  }

  private Result issueOnOwner(IssueRequest request, FileTarget fileTarget) {
    Long environmentId = fileTarget.environmentId();
    ClusterOwnerRoute ownerRoute =
        clusterNodes
            .route(new EnvironmentId(environmentId))
            .orElseThrow(
                () ->
                    DomainException.unavailable(
                        "ENVIRONMENT_OFFLINE", "Target Environment has no current READY owner"));
    if (!ownerRoute.local()) {
      throw DomainException.unavailable(
          "ENVIRONMENT_UNAVAILABLE", "Target owner route changed during grant issuance");
    }
    byte[] subjectKey = decodePublicKey(request.publicKey());
    final Grant streamGrant;
    Daemon target = routes.requireReadyDaemon(environmentId);
    if (request.request().receiptId() != null) {
      var file =
          FileStreamGrant.newBuilder()
              .setRead(
                  FileReadGrant.newBuilder()
                      .setManagedEntryId(fileTarget.managedEntryId().toString()))
              .build();
      streamGrant = makeGrant(subjectKey, request.request().operationId(), file);
    } else {
      var uploadGrant =
          authorizeUpload(request.userId(), request.spaceId(), target, request.request());
      var file =
          FileStreamGrant.newBuilder()
              .setUpload(
                  FileUploadGrant.newBuilder()
                      .setCwd(uploadGrant.cwd())
                      .setOperationKey(uploadGrant.operationKey()))
              .build();
      streamGrant = makeGrant(subjectKey, request.request().operationId(), file);
    }

    var registry = daemonServer.grantRegistry();
    observe(registry);
    var key =
        new FileKey(
            new EnvironmentId(environmentId), target.instanceId().toString(), streamGrant.getKey());
    // Registry presence is owner-wide; derive one Owner per (connection/source holder, FileKey)
    // while keeping the RPC holder as the physical connection or source holder.
    UUID holderId =
        UUID.nameUUIDFromBytes(
            (request.holderId()
                    + ":"
                    + environmentId
                    + ":"
                    + target.instanceId()
                    + ":"
                    + request.publicKey()
                    + ":"
                    + request.request().operationId())
                .getBytes(StandardCharsets.UTF_8));
    var grantOwner =
        new DaemonGrantRegistry.Owner(request.userId(), request.loginSessionId(), holderId);
    HolderKey holder =
        new HolderKey(request.userId(), request.loginSessionId(), request.holderId());
    boolean[] appliedGrant = {false};
    Runnable apply =
        () -> {
          var item =
              new Metadata(
                  holder,
                  request.spaceId(),
                  target,
                  request.request(),
                  grantOwner,
                  nowNanos(),
                  null);
          Metadata previous = null;
          try {
            CompletionStage<Void> applied;
            presenceLock.lock();
            try {
              previous = metadata.put(key, item);
              applied =
                  registry.upsert(key.environmentId(), key.instanceId(), grantOwner, streamGrant);
            } finally {
              presenceLock.unlock();
            }
            applied.toCompletableFuture().join();
            appliedGrant[0] = true;
          } catch (RuntimeException failed) {
            Metadata restored = previous;
            metadata.computeIfPresent(
                key, (ignored, current) -> current == item ? restored : current);
            if (failed instanceof CompletionException) {
              throw DomainException.unavailable(
                  "DAEMON_GRANT_UNAVAILABLE", "Target Daemon did not apply the file grant", failed);
            }
            throw failed;
          }
        };
    if (request.loginSessionId() == null) {
      apply.run();
    } else {
      try {
        browserGrants.issue(grantOwner, apply);
      } catch (RuntimeException failed) {
        if (appliedGrant[0] && !isBrowserGrantDenied(failed)) {
          revoke(registry, key, grantOwner);
        }
        throw failed;
      }
    }
    // An access hint can precede metadata installation or the first committed registry entry.
    UploadGrant upload;
    try {
      upload = recheckAccess(request.userId(), request.spaceId(), target, request.request());
    } catch (RuntimeException denied) {
      revoke(registry, key, grantOwner);
      throw denied;
    }
    if (upload != null) {
      authorization.trackUpload(upload);
    }
    var mux = settings.get().mux();
    return new Result(
        environmentId,
        target.instanceId().toString(),
        target.publicKey(),
        mux.stunUrls().isEmpty() ? null : new P2p(mux.stunUrls()));
  }

  private FileTarget resolveTarget(
      Long userId, Long space, Long requestedEnvironment, Request request) {
    if (request.receiptId() == null) {
      if (requestedEnvironment == null || !requestedEnvironment.equals(request.environmentId())) {
        throw DomainException.validation("environmentId", "Upload target is required");
      }
      return new FileTarget(requestedEnvironment, null);
    }
    var receipt = authorization.authorizeRead(userId, space, request.receiptId());
    if ((requestedEnvironment != null && !requestedEnvironment.equals(receipt.environmentId()))
        || (request.environmentId() != null
            && !request.environmentId().equals(receipt.environmentId()))) {
      throw DomainException.forbidden(
          "TEMP_RELAY_DENIED", "Temp relay is not allowed for this target");
    }
    return new FileTarget(receipt.environmentId(), receipt.managedEntryId());
  }

  private static void requireRequest(IssueRequest request) {
    if (request == null
        || request.userId() == null
        || request.holderId() == null
        || request.spaceId() == null
        || request.request() == null
        || request.request().operationId() == null) {
      throw DomainException.validation("request", "File grant request is incomplete");
    }
    Request file = request.request();
    if (file.receiptId() != null) {
      if (file.cwd() != null
          || file.sessionId() != null
          || file.threadId() != null
          || file.createKey() != null) {
        throw DomainException.validation("request", "File read request has upload fields");
      }
    } else if (file.environmentId() == null
        || file.cwd() == null
        || (file.sessionId() != null
            ? (file.threadId() == null || file.createKey() != null)
            : (file.threadId() != null || file.createKey() == null))) {
      throw DomainException.validation("request", "File upload request is incomplete");
    }
  }

  private Boolean holderAbsent(UUID peer, HolderRequest request) throws IOException {
    try {
      if (request == null
          || request.environmentId() == null
          || request.userId() == null
          || request.holderId() == null
          || Uuids.parseCanonicalOrNull(request.daemonInstanceId()) == null) {
        throw DomainException.validation("request", "Holder absence request is incomplete");
      }
      EnvironmentId environment = new EnvironmentId(request.environmentId());
      ClusterOwnerRoute owner = clusterNodes.route(environment).orElse(null);
      if (owner == null || !owner.local()) {
        throw DomainException.unavailable("ENVIRONMENT_UNAVAILABLE", "Target owner route changed");
      }
      var holder = new HolderKey(request.userId(), request.loginSessionId(), request.holderId());
      var registry = daemonServer.grantRegistry();
      metadata.forEach(
          (key, item) -> {
            if (key.environmentId().equals(environment)
                && key.instanceId().equals(request.daemonInstanceId())
                && item.connection().equals(holder)) {
              markHolderAbsent(registry, key, item);
            }
          });
      return true;
    } catch (DomainException failure) {
      String code = failure.reason() == null ? failure.code().code() : failure.reason();
      throw new NodeRpc.Failure(code, failure.getMessage());
    }
  }

  private void markHolderAbsent(DaemonGrantRegistry registry, FileKey key, Metadata observed) {
    presenceLock.lock();
    try {
      // A renewal that already replaced the observed metadata keeps its holder present.
      if (observed.absentSince() == null) {
        if (metadata.replace(key, observed, observed.absent(nowNanos()))) {
          registry.setHolderPresent(observed.owner(), false);
        }
      } else if (metadata.get(key) == observed) {
        registry.setHolderPresent(observed.owner(), false);
      }
    } finally {
      presenceLock.unlock();
    }
  }

  long nowNanos() {
    return System.nanoTime();
  }

  void expireDormantHolders() {
    long now = nowNanos();

    var registry = daemonServer.grantRegistry();
    metadata.forEach(
        (key, item) -> {
          if (lifecycleWorker.isShutdown()) {
            return;
          }
          long age = now - item.lastActivity();
          if (item.absentSince() != null) {
            if (age >= HOLDER_ABSENT_NANOS + GRANT_LEASE_NANOS
                && now - item.absentSince() >= GRANT_LEASE_NANOS) {
              metadata.remove(key, item);
            }
          } else if (age >= HOLDER_ABSENT_NANOS) {
            try {
              markHolderAbsent(registry, key, item);
            } catch (RuntimeException failed) {
              log.warn(
                  "Could not lapse dormant file grant holder: {}",
                  failed.getClass().getSimpleName());
            }
          }
        });
  }

  @PreDestroy
  void close() {
    lock.lock();
    try {
      lifecycleWorker.shutdownNow();
    } finally {
      lock.unlock();
    }
  }

  private void observe(DaemonGrantRegistry registry) {
    if (observedRegistries.putIfAbsent(registry, Boolean.TRUE) == null) {
      registry.addRevocationListener(
          entry -> {
            var key =
                new FileKey(
                    entry.environmentId(), entry.daemonInstanceId(), entry.grant().getKey());
            metadata.computeIfPresent(
                key,
                (ignored, current) -> {
                  if (!current.owner().equals(entry.owner())) {
                    return current;
                  }
                  if (current.request().receiptId() == null) {
                    authorization.forgetUpload(current.daemon(), current.request().operationId());
                  }
                  return null;
                });
          });
    }
  }

  void reconcileFileGrants() {
    runRecheck(null, true);
  }

  private void runRecheck(Long environment, boolean periodic) {
    try {
      if (periodic) {
        expireDormantHolders();
      }
      recheckAll(environment, periodic);
    } catch (RuntimeException failure) {
      log.warn("File grant lifecycle check failed type={}", failure.getClass().getSimpleName());
    }
  }

  private void recheckArchived(String payload) {
    Long environmentId;
    try {
      environmentId = DecimalLongs.parsePositive(payload, "id");
    } catch (IllegalArgumentException invalid) {
      environmentId = null;
    }
    requestRecheck(environmentId);
  }

  private void requestRecheck(Long environment) {
    lock.lock();
    try {
      if (lifecycleWorker.isShutdown()) {
        return;
      }
      if (recheckQueued) {
        // A general hint or two different environments require a full pass.
        if (!Objects.equals(pendingEnvironment, environment)) {
          pendingEnvironment = null;
        }
        return;
      }
      pendingEnvironment = environment;
      recheckQueued = true;
      lifecycleWorker.execute(
          () -> {
            Long requestedEnvironment;
            lock.lock();
            try {
              requestedEnvironment = pendingEnvironment;
              pendingEnvironment = null;
              // Hints arriving during the check can queue exactly one more pass.
              recheckQueued = false;
            } finally {
              lock.unlock();
            }
            runRecheck(requestedEnvironment, false);
          });
    } finally {
      lock.unlock();
    }
  }

  private void recheckAll(Long archivedEnvironment, boolean activeOnly) {
    for (var entry : metadata.entrySet()) {
      if (lifecycleWorker.isShutdown()) {
        return;
      }
      var key = entry.getKey();
      var item = entry.getValue();
      if ((activeOnly && item.absentSince() != null)
          || (archivedEnvironment != null
              && !archivedEnvironment.equals(item.daemon().environmentId()))) {
        continue;
      }
      try {
        recheckAccess(item.owner().userId(), item.spaceId(), item.daemon(), item.request());
      } catch (RuntimeException failure) {
        if (lifecycleWorker.isShutdown()) {
          return;
        }
        try {
          handleRecheckFailure(key, item, failure);
        } catch (RuntimeException cleanupFailure) {
          log.warn(
              "File grant lifecycle failure handling failed operation={} type={}",
              key.grant().getReference(),
              cleanupFailure.getClass().getSimpleName());
        }
      }
    }
  }

  private void handleRecheckFailure(FileKey key, Metadata item, RuntimeException failure) {
    if (isDefinitiveAccessLoss(failure)) {
      revokeIfUnchanged(daemonServer.grantRegistry(), key, item);
      return;
    }
    log.warn(
        "File grant authorization check unavailable operation={} type={}",
        key.grant().getReference(),
        failure.getClass().getSimpleName());
    markHolderAbsent(daemonServer.grantRegistry(), key, item);
  }

  private void revokeIfUnchanged(DaemonGrantRegistry registry, FileKey key, Metadata observed) {
    presenceLock.lock();
    try {
      if (lifecycleWorker.isShutdown() || metadata.get(key) != observed) {
        return;
      }
      revoke(registry, key, observed.owner());
    } finally {
      presenceLock.unlock();
    }
  }

  private static boolean isDefinitiveAccessLoss(RuntimeException failure) {
    if (!(failure instanceof DomainException domain)) {
      return false;
    }
    return switch (domain.code()) {
      case FORBIDDEN,
          UNAUTHORIZED,
          NOT_FOUND,
          CONFLICT,
          VALIDATION,
          VERSION_CONFLICT,
          DUPLICATE,
          IN_USE -> true;
      case UNAVAILABLE, UPSTREAM_FAILED, INTERNAL -> false;
    };
  }

  private static boolean isBrowserGrantDenied(RuntimeException failure) {
    return failure instanceof DomainException domain
        && domain.code() == DomainErrorCode.FORBIDDEN
        && "TEMP_RELAY_DENIED".equals(domain.reason());
  }

  private UploadGrant recheckAccess(Long userId, Long space, Daemon target, Request request) {
    if (request.receiptId() != null) {
      resolveTarget(userId, space, target.environmentId(), request);
      return null;
    }
    return authorizeUpload(userId, space, target, request);
  }

  private UploadGrant authorizeUpload(Long userId, Long space, Daemon target, Request request) {
    String creationKeyHash =
        request.createKey() == null
            ? null
            : TempRelayAuthorization.creationKeyHash(userId, space, request.createKey());
    return authorization.authorizeUpload(
        userId,
        space,
        target,
        request.cwd(),
        request.sessionId(),
        request.threadId(),
        creationKeyHash,
        request.operationId());
  }

  public void holderDisconnected(BrowserSource source, Long loginSessionId) {
    HolderKey key = new HolderKey(source.userId(), loginSessionId, source.connectionId());
    Set<HolderRoute> routes = holderRoutes.remove(key);
    if (routes == null) {
      return;
    }
    notifyDisconnected(key, routes);
  }

  private void notifyDisconnected(HolderKey key, Set<HolderRoute> routes) {
    RuntimeException failure = null;
    for (HolderRoute route : routes) {
      ClusterOwnerRoute owner = clusterNodes.route(route.environmentId()).orElse(null);
      if (owner == null || !owner.nodeInstanceId().equals(route.nodeInstanceId())) {
        continue;
      }
      var request =
          new HolderRequest(
              route.environmentId().value(),
              route.instanceId(),
              key.userId(),
              key.loginSessionId(),
              key.holderId());
      try {
        if (owner.local()) {
          holderAbsent(owner.nodeInstanceId(), request);
        } else if (!rpc.call(owner.nodeInstanceId(), HOLDER_ABSENT, request, RPC_TIMEOUT)) {
          throw DomainException.unavailable(
              "DAEMON_GRANT_UNAVAILABLE", "Owner did not mark the file holder absent");
        }
      } catch (IOException | RuntimeException unavailable) {
        if (failure == null) {
          failure =
              DomainException.unavailable(
                  "DAEMON_GRANT_UNAVAILABLE",
                  "Unable to mark a file grant holder absent",
                  unavailable);
        } else {
          failure.addSuppressed(unavailable);
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  private void revoke(DaemonGrantRegistry registry, FileKey key, DaemonGrantRegistry.Owner owner) {
    // Stop local renewal even if the control queue cannot accept the revocation.
    registry.setHolderPresent(owner, false);
    try {
      registry
          .revoke(
              key.environmentId(),
              key.instanceId(),
              entry -> entry.owner().equals(owner) && entry.grant().getKey().equals(key.grant()))
          .whenComplete(
              (ignored, failure) -> {
                if (failure != null) {
                  log.warn(
                      "File grant revocation failed for operation {}",
                      key.grant().getReference(),
                      failure);
                }
              });
    } catch (IllegalStateException unavailable) {
      log.warn(
          "File grant route unavailable for operation {}", key.grant().getReference(), unavailable);
    }
  }

  private static Grant makeGrant(byte[] subjectKey, UUID reference, FileStreamGrant file) {
    GrantKey key =
        GrantKey.newBuilder()
            .setSubjectKey(ByteString.copyFrom(subjectKey))
            .setStreamType("file")
            .setReference(reference.toString())
            .build();
    return Grant.newBuilder()
        .setKey(key)
        .setParams(ByteString.copyFrom(file.toByteArray()))
        .build();
  }

  private static byte[] decodePublicKey(String value) {
    if (value == null) {
      throw new IllegalArgumentException("Invalid browser public key");
    }
    try {
      byte[] key = Base64.getUrlDecoder().decode(value);
      if (key.length != 32
          || !Base64.getUrlEncoder().withoutPadding().encodeToString(key).equals(value)) {
        throw new IllegalArgumentException("Invalid browser public key");
      }
      return key;
    } catch (IllegalArgumentException invalid) {
      throw new IllegalArgumentException("Invalid browser public key", invalid);
    }
  }
}
