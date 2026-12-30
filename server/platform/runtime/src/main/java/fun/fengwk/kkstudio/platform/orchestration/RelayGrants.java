package fun.fengwk.kkstudio.platform.orchestration;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioAccountService.GrantEligibility;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.DaemonGrantRpc;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey.Kind;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecStreamGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileCopyGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileStreamGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.CopyScope;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRouteOwnerSql;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger.Operation;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** Runtime authorization for Daemon routes and execution stream grants. */
@Component
@Slf4j
public final class RelayGrants implements AutoCloseable {
  private final JdbcClient jdbc;
  private final ExecutionLookup executions;
  private final BrowserGrants browserGrants;
  private final StudioAccountService accounts;
  private final EnvironmentOwnerRoutes nodes;
  private final NodeRpc nodeRpc;
  private final EnvironmentRegistry environmentRegistry;
  private final ObjectProvider<EnvironmentDaemonServer> daemonServer;
  private final SystemSettingsSnapshot settings;
  private final PostgresqlEnvOperationLedger operationLedger;

  public record P2p(List<String> stunUrls, int daemonUdpPort) {}

  public record Target(Long environmentId, UUID daemonInstanceId, String publicKey, P2p p2p) {}

  private record ExecutionGrantRoute(
      Long environmentId,
      UUID daemonInstanceId,
      UUID ownerNodeId,
      boolean localOwner,
      String streamType,
      String reference,
      DaemonGrantRegistry.Owner owner) {}

  private record GrantRoute(EnvironmentId environmentId, String instanceId) {}

  private static final long LIFECYCLE_CHECK_SECONDS = 15;
  private static final int ACCOUNT_CHECK_BATCH_SIZE = 128;

  private final ConcurrentMap<Long, Set<ExecutionGrantRoute>> executionGrants =
      new ConcurrentHashMap<>();
  private final ScheduledExecutorService lifecycleWorker;
  private final EnvironmentRepository environments;
  private final ReentrantLock lock = new ReentrantLock();
  private boolean reconcileQueued;
  private final Map<Long, Long> accountHints = new HashMap<>();
  private long accountHintSequence;

  @Autowired
  public RelayGrants(
      JdbcClient jdbc,
      ExecutionLookup executions,
      PostgresqlEnvOperationLedger operationLedger,
      ObjectProvider<EnvironmentDaemonServer> daemonServer,
      SystemSettingsSnapshot settings,
      EnvironmentOwnerRoutes nodes,
      NodeRpc nodeRpc,
      EnvironmentRegistry environmentRegistry,
      EnvironmentRepository environments,
      NotificationBus notifications,
      BrowserGrants browserGrants,
      StudioAccountService accounts) {
    this(
        jdbc,
        executions,
        operationLedger,
        daemonServer,
        settings,
        nodes,
        nodeRpc,
        environmentRegistry,
        environments,
        notifications,
        browserGrants,
        accounts,
        Executors.newSingleThreadScheduledExecutor(
            task -> {
              Thread thread = new Thread(task, "execution-grant-lifecycle");
              thread.setDaemon(true);
              return thread;
            }),
        Duration.ofSeconds(LIFECYCLE_CHECK_SECONDS));
  }

  RelayGrants(
      JdbcClient jdbc,
      ExecutionLookup executions,
      PostgresqlEnvOperationLedger operationLedger,
      ObjectProvider<EnvironmentDaemonServer> daemonServer,
      SystemSettingsSnapshot settings,
      EnvironmentOwnerRoutes nodes,
      NodeRpc nodeRpc,
      EnvironmentRegistry environmentRegistry,
      EnvironmentRepository environments,
      NotificationBus notifications,
      BrowserGrants browserGrants,
      StudioAccountService accounts,
      ScheduledExecutorService lifecycleWorker,
      Duration lifecycleCheckInterval) {
    this.jdbc = jdbc;
    this.executions = executions;
    this.browserGrants = browserGrants;
    this.accounts = accounts;
    this.nodes = nodes;
    this.nodeRpc = nodeRpc;
    this.environmentRegistry = environmentRegistry;
    this.daemonServer = daemonServer;
    this.settings = settings;
    this.operationLedger = operationLedger;
    this.environments = environments;
    this.lifecycleWorker = Objects.requireNonNull(lifecycleWorker, "lifecycleWorker");
    Objects.requireNonNull(lifecycleCheckInterval, "lifecycleCheckInterval");
    lifecycleWorker.scheduleWithFixedDelay(
        this::reconcileGrants,
        lifecycleCheckInterval.toMillis(),
        lifecycleCheckInterval.toMillis(),
        TimeUnit.MILLISECONDS);
    notifications.subscribe(
        "chat_space_access", ignored -> requestReconcile(), this::requestReconcile);
    notifications.subscribe(
        "studio_account_disabled", this::accountChanged, this::requestReconcile);
    notifications.subscribe("studio_account_enabled", this::accountChanged, this::requestReconcile);
    notifications.subscribe(
        "studio_account_logout",
        payload -> Thread.startVirtualThread(() -> browserGrants.logout(payload)),
        this::requestReconcile);
  }

  /**
   * On the source owner, resolve a verified original execution (never accept Actor or space from
   * Go).
   */
  public Target issueExec(Long executionId, Long targetId, Long operationId, String workdir) {
    var execution = executions.find(executionId).orElse(null);
    if (execution == null || execution.environment().equals(targetId)) {
      return null;
    }
    Daemon source = readyDaemon(execution.environment());
    Daemon target = readyDaemon(targetId);
    if (source == null
        || target == null
        || !daemonSupports(source, "exec")
        || !daemonSupports(target, "exec")) {
      return null;
    }
    if (!execRegistered(
        executionId, execution.controlId(), operationId, source.environmentId(), target)) {
      return null;
    }
    Grant grant =
        makeGrant(
            source.publicKey(),
            "exec",
            operationId,
            ExecStreamGrant.newBuilder()
                .setExecutionId(executionId)
                .setControlId(execution.controlId())
                .setWorkdir(workdir)
                .build()
                .toByteString());
    return upsert(executionId, execution, target, grant);
  }

  public Target issueCopyDaemon(Long targetId, CopyScope scope) {
    Long executionId = scope.executionId();
    var execution = executions.find(executionId).orElse(null);
    if (execution == null || !scope.controlId().equals(execution.controlId())) {
      return null;
    }
    Daemon source = readyDaemon(execution.environment());
    Daemon target = readyDaemon(targetId);
    if (source == null
        || target == null
        || !daemonSupports(source, "file")
        || !daemonSupports(target, "file")
        || !copyRegistered(scope, execution.environment(), target)) {
      return null;
    }
    FileCopyGrant.Builder copy =
        FileCopyGrant.newBuilder().setExecutionId(executionId).setControlId(execution.controlId());
    if (scope.mode().equals("read")) {
      copy.setReadPath(scope.path());
    } else {
      copy.setWritePath(scope.path());
    }
    Grant grant =
        makeGrant(
            source.publicKey(),
            "file",
            scope.operationId(),
            FileStreamGrant.newBuilder().setCopy(copy).build().toByteString());
    return upsert(executionId, execution, target, grant);
  }

  private Target upsert(
      Long executionId, ExecutionLookup.Execution execution, Daemon target, Grant grant) {
    EnvironmentId environment = EnvironmentId.of(target.environmentId());
    ClusterOwnerRoute route = nodes.route(environment).orElse(null);
    if (route == null) {
      return null;
    }
    var owner =
        new DaemonGrantRegistry.Owner(execution.actor(), null, executionHolder(executionId));
    var grantKey = grant.getKey();
    var tracked = trackExecutionGrant(executionId, target, route, grantKey, owner);
    try {
      if (route.local()) {
        daemonServer
            .getObject()
            .grantRegistry()
            .upsert(environment, target.instanceId().toString(), owner, grant)
            .toCompletableFuture()
            .join();
      } else {
        var request =
            new DaemonGrantRpc.UpsertRequest(
                target.environmentId(),
                target.instanceId().toString(),
                owner,
                grantKey.getSubjectKey().toByteArray(),
                grantKey.getStreamType(),
                grantKey.getReference(),
                grant.getParams().toByteArray());
        DaemonGrantRpc.Ack ack =
            nodeRpc.call(
                route.nodeInstanceId(), DaemonGrantRpc.UPSERT, request, Duration.ofSeconds(15));
        if (!ack.applied()) {
          return null;
        }
      }
    } catch (CompletionException | IllegalStateException | IOException unavailable) {
      return null;
    }
    trackExecutionGrant(executionId, target, route, grantKey, owner);
    if (executions.find(executionId).isEmpty()) {
      // Execution can end between registration and ACK. Only clean up this route here.
      retireExecutionGrant(executionId, tracked);
      return null;
    }
    // The source can stay active while an extra endpoint loses its grant during the ACK.
    Long operationId = DecimalLongs.parsePositive(grantKey.getReference(), "operationId");
    if (operationLedger.authorized(operationId).isEmpty()) {
      revokeOperation(
          target.environmentId(),
          target.instanceId(),
          executionId,
          operationId,
          grantKey.getStreamType());
      return null;
    }
    return new Target(
        target.environmentId(),
        target.instanceId(),
        target.publicKey(),
        p2p(execution, target.environmentId()));
  }

  private ExecutionGrantRoute trackExecutionGrant(
      Long executionId,
      Daemon target,
      ClusterOwnerRoute route,
      GrantKey key,
      DaemonGrantRegistry.Owner owner) {
    var tracked =
        new ExecutionGrantRoute(
            target.environmentId(),
            target.instanceId(),
            route.nodeInstanceId(),
            route.local(),
            key.getStreamType(),
            key.getReference(),
            owner);
    executionGrants.compute(
        executionId,
        (ignored, routes) -> {
          var current =
              routes == null ? ConcurrentHashMap.<ExecutionGrantRoute>newKeySet() : routes;
          current.add(tracked);
          return current;
        });
    return tracked;
  }

  public void revokeOperation(
      Target target, Long executionId, Long operationId, String streamType) {
    revokeOperation(
        target.environmentId(), target.daemonInstanceId(), executionId, operationId, streamType);
  }

  public void revokeOperation(
      Long environmentId,
      UUID daemonInstanceId,
      Long executionId,
      Long operationId,
      String streamType) {
    EnvironmentId environment = EnvironmentId.of(environmentId);
    ClusterOwnerRoute route = nodes.route(environment).orElse(null);
    if (route == null) {
      return;
    }
    try {
      if (route.local()) {
        daemonServer
            .getObject()
            .grantRegistry()
            .revoke(
                environment,
                daemonInstanceId.toString(),
                entry ->
                    entry.owner().holderId().equals(executionHolder(executionId))
                        && streamType.equals(entry.grant().getKey().getStreamType())
                        && operationId.toString().equals(entry.grant().getKey().getReference()))
            .toCompletableFuture()
            .join();
      } else {
        DaemonGrantRpc.Ack ack =
            nodeRpc.call(
                route.nodeInstanceId(),
                DaemonGrantRpc.REVOKE,
                new DaemonGrantRpc.RevokeRequest(
                    environmentId,
                    daemonInstanceId.toString(),
                    executionHolder(executionId),
                    streamType,
                    operationId.toString()),
                Duration.ofSeconds(15));
        if (!ack.applied()) {
          throw DomainException.unavailable(
              "DAEMON_GRANT_UNAVAILABLE", "Target Daemon did not apply the grant revocation");
        }
      }
    } catch (CompletionException | IllegalStateException | IOException unavailable) {
      throw DomainException.unavailable(
          "DAEMON_GRANT_UNAVAILABLE",
          "Target Daemon did not apply the grant revocation",
          unavailable);
    }
    executionGrants.computeIfPresent(
        executionId,
        (ignored, routes) -> {
          routes.removeIf(
              routeEntry ->
                  routeEntry.environmentId().equals(environmentId)
                      && routeEntry.daemonInstanceId().equals(daemonInstanceId)
                      && routeEntry.streamType().equals(streamType)
                      && routeEntry.reference().equals(operationId.toString()));
          return routes.isEmpty() ? null : routes;
        });
  }

  private P2p p2p(ExecutionLookup.Execution execution, Long targetId) {
    Environment source = environments.getById(execution.environment());
    Environment target = environments.getById(targetId);
    if (source == null || target == null) {
      return null;
    }
    if ((source.isRelayOnly() && !execution.actor().equals(source.getOwnerUserId()))
        || (target.isRelayOnly() && !execution.actor().equals(target.getOwnerUserId()))) {
      return null;
    }
    var mux = settings.get().mux();
    return mux.stunUrls().isEmpty() && mux.daemonUdpPort() == 0
        ? null
        : new P2p(mux.stunUrls(), mux.daemonUdpPort());
  }

  private void requestReconcile() {
    lock.lock();
    try {
      if (reconcileQueued || lifecycleWorker.isShutdown()) {
        return;
      }
      reconcileQueued = true;
      lifecycleWorker.execute(
          () -> {
            lock.lock();
            try {
              // A hint during this run must schedule one more pass.
              reconcileQueued = false;
            } finally {
              lock.unlock();
            }
            reconcileGrants();
          });
    } finally {
      lock.unlock();
    }
  }

  private void accountChanged(String payload) {
    lock.lock();
    try {
      try {
        accountHints.put(DecimalLongs.parsePositive(payload, "id"), ++accountHintSequence);
      } catch (IllegalArgumentException malformed) {
        log.warn("Ignoring malformed account grant notification");
        return;
      }
      requestReconcile();
    } finally {
      lock.unlock();
    }
  }

  void reconcileGrants() {
    try {
      reconcileGrantsOnce();
    } catch (RuntimeException failure) {
      log.warn("Grant reconciliation failed type={}", failure.getClass().getSimpleName());
    }
  }

  private void reconcileGrantsOnce() {
    Map<Long, Optional<Execution>> active = new HashMap<>();
    var registry = daemonServer.getObject().grantRegistry();
    Map<Long, Long> hints;
    lock.lock();
    try {
      hints = Map.copyOf(accountHints);
    } finally {
      lock.unlock();
    }
    var snapshot = registry.reconcileSnapshot();
    Set<Long> users = new HashSet<>(snapshot.userIds());
    var entries = snapshot.entries();
    Set<Long> browserUsers = new HashSet<>();
    for (var entry : entries) {
      var owner = entry.owner();
      if (owner.loginSessionId() != null) {
        browserUsers.add(owner.userId());
      }
    }
    users.addAll(hints.keySet());
    var eligibility = reconcileAccountStatuses(registry, users, browserUsers, hints);
    browserGrants.reconcile(registry, entries, eligibility);
    reconcileOwnedExecutionGrants(registry, entries, eligibility, active);
    reconcileTrackedExecutionGrants(active);
  }

  private Map<Long, Optional<GrantEligibility>> reconcileAccountStatuses(
      DaemonGrantRegistry registry,
      Set<Long> users,
      Set<Long> browserUsers,
      Map<Long, Long> hints) {
    Map<Long, Optional<GrantEligibility>> eligibility = new HashMap<>();
    List<Long> ids = new ArrayList<>(users);
    for (int start = 0; start < ids.size(); start += ACCOUNT_CHECK_BATCH_SIZE) {
      var batch = ids.subList(start, Math.min(start + ACCOUNT_CHECK_BATCH_SIZE, ids.size()));
      Set<Long> batchBrowserUsers = new HashSet<>(batch);
      batchBrowserUsers.retainAll(browserUsers);
      Map<Long, GrantEligibility> accountsById;
      try {
        accountsById = accounts.grantEligibility(batch, batchBrowserUsers);
      } catch (RuntimeException unavailable) {
        log.warn(
            "Grant account eligibility check failed type={}",
            unavailable.getClass().getSimpleName());
        // Keep the existing account fence but stop renewing unverified holders.
        batch.forEach(user -> eligibility.put(user, Optional.empty()));
        continue;
      }
      for (Long user : batch) {
        var account = accountsById.getOrDefault(user, new GrantEligibility(false, Set.of()));
        if (applyAccountStatus(registry, user, hints.get(user), account.enabled())) {
          eligibility.put(user, Optional.of(account));
        }
      }
    }
    return eligibility;
  }

  private boolean applyAccountStatus(
      DaemonGrantRegistry registry, Long user, Long observedHint, boolean enabled) {
    lock.lock();
    try {
      // A hint received while the database read was in flight requires a fresh read for this user.
      if (!Objects.equals(accountHints.get(user), observedHint)) {
        return false;
      }
      if (enabled) {
        registry.enableUser(user);
      } else {
        registry.disableUser(user);
      }
      accountHints.remove(user);
      return true;
    } finally {
      lock.unlock();
    }
  }

  private void reconcileTrackedExecutionGrants(Map<Long, Optional<Execution>> active) {
    executionGrants.forEach(
        (executionId, routes) -> {
          try {
            if (active.computeIfAbsent(executionId, executions::find).isPresent()) {
              return;
            }
          } catch (RuntimeException failure) {
            log.warn(
                "execution grant lifecycle lookup failed executionId={} type={}",
                executionId,
                failure.getClass().getSimpleName());
            return;
          }
          for (ExecutionGrantRoute route : List.copyOf(routes)) {
            retireExecutionGrant(executionId, route);
          }
        });
  }

  private void retireExecutionGrant(Long executionId, ExecutionGrantRoute route) {
    try {
      if (endExecutionGrant(executionId, route)) {
        executionGrants.computeIfPresent(
            executionId,
            (ignored, routes) -> {
              routes.remove(route);
              return routes.isEmpty() ? null : routes;
            });
      }
    } catch (RuntimeException failure) {
      log.warn(
          "execution grant revocation failed executionId={} environmentId={} type={}",
          executionId,
          route.environmentId(),
          failure.getClass().getSimpleName());
    }
  }

  static UUID executionHolder(Long executionId) {
    return UUID.nameUUIDFromBytes(
        ("execution-grant:" + executionId).getBytes(StandardCharsets.UTF_8));
  }

  private static Long executionId(Grant grant) {
    // Studio Temp transfers also have no login session, but their holder is an operation.
    String type = grant.getKey().getStreamType();
    try {
      long id =
          switch (type) {
            case "exec" -> ExecStreamGrant.parseFrom(grant.getParams()).getExecutionId();
            case "file" -> FileStreamGrant.parseFrom(grant.getParams()).getCopy().getExecutionId();
            default -> 0;
          };
      return id > 0 ? id : null;
    } catch (InvalidProtocolBufferException failure) {
      log.warn(
          "invalid file grant params reference={} reason={}",
          grant.getKey().getReference(),
          failure.getMessage());
      return null;
    }
  }

  private void reconcileOwnedExecutionGrants(
      DaemonGrantRegistry registry,
      List<DaemonGrantRegistry.Entry> entries,
      Map<Long, Optional<GrantEligibility>> eligibility,
      Map<Long, Optional<Execution>> active) {
    Map<DaemonGrantRegistry.Owner, List<DaemonGrantRegistry.Entry>> holders = new HashMap<>();
    Map<Long, Optional<Operation>> operations = new HashMap<>();
    Map<GrantRoute, Set<DaemonGrantRegistry.Entry>> revoked = new HashMap<>();
    Map<DaemonGrantRegistry.Owner, Boolean> presence = new HashMap<>();
    for (var entry : entries) {
      if (entry.owner().loginSessionId() == null && executionId(entry.grant()) != null) {
        holders.computeIfAbsent(entry.owner(), ignored -> new ArrayList<>()).add(entry);
      }
    }
    holders.forEach(
        (owner, grants) -> {
          var account = eligibility.get(owner.userId());
          if (account == null || account.isPresent() && !account.get().enabled()) {
            return;
          }
          try {
            var execution =
                active
                    .computeIfAbsent(executionId(grants.getFirst().grant()), executions::find)
                    .orElse(null);
            if (execution == null || !execution.actor().equals(owner.userId())) {
              presence.put(owner, false);
              Set<GrantRoute> routes = new HashSet<>();
              for (var entry : grants) {
                routes.add(new GrantRoute(entry.environmentId(), entry.daemonInstanceId()));
              }
              routes.forEach(
                  route ->
                      revokeOwned(
                          route,
                          () ->
                              registry.endExecutionOwner(
                                  route.environmentId(), route.instanceId(), owner)));
              return;
            }
            boolean verified = account.isPresent();
            for (var entry : grants) {
              var key = entry.grant().getKey();
              Long operationId = DecimalLongs.parsePositive(key.getReference(), "operationId");
              var op =
                  operations.computeIfAbsent(operationId, operationLedger::authorized).orElse(null);
              if (op == null || !matchesGrant(execution, entry, op)) {
                verified = false;
                var route = new GrantRoute(entry.environmentId(), entry.daemonInstanceId());
                revoked.computeIfAbsent(route, ignored -> new HashSet<>()).add(entry);
              }
            }
            presence.put(owner, verified);
          } catch (RuntimeException failure) {
            presence.put(owner, false);
            log.warn(
                "Execution grant eligibility check failed executionId={} type={}",
                owner.holderId(),
                failure.getClass().getSimpleName());
          }
        });
    registry.setHoldersPresent(presence);
    revoked.forEach(
        (route, grants) ->
            revokeOwned(
                route,
                () ->
                    registry.revoke(route.environmentId(), route.instanceId(), grants::contains)));
  }

  private static boolean matchesGrant(
      Execution execution, DaemonGrantRegistry.Entry entry, Operation op) {
    boolean copy = "file".equals(entry.grant().getKey().getStreamType());
    Long target = entry.environmentId().value();
    return op.matches(
            copy ? Kind.COPY : Kind.EXEC,
            executionId(entry.grant()),
            execution.environment(),
            execution.controlId())
        && (op.host().equals(target) && op.instance().toString().equals(entry.daemonInstanceId())
            || copy && target.equals(op.copyFrom()));
  }

  private static void revokeOwned(GrantRoute route, Supplier<CompletionStage<Void>> revoke) {
    try {
      revoke
          .get()
          .whenComplete(
              (ignored, failure) -> {
                if (failure != null) {
                  log.warn("Execution grant revocation failed for {}", route, failure);
                }
              });
    } catch (RuntimeException failure) {
      log.warn("Execution grant revocation failed for {}", route, failure);
    }
  }

  private boolean endExecutionGrant(Long executionId, ExecutionGrantRoute route) {
    if (route.localOwner()) {
      DaemonGrantRegistry registry = daemonServer.getObject().grantRegistry();
      try {
        registry
            .endExecutionOwner(
                EnvironmentId.of(route.environmentId()),
                route.daemonInstanceId().toString(),
                route.owner())
            .toCompletableFuture()
            .join();
      } catch (CompletionException | IllegalStateException unavailable) {
        log.warn(
            "execution grants will lapse after daemon control loss executionId={} environmentId={}",
            executionId,
            route.environmentId());
      }
      return true;
    }
    try {
      DaemonGrantRpc.Ack ack =
          nodeRpc.call(
              route.ownerNodeId(),
              DaemonGrantRpc.END_EXECUTION,
              new DaemonGrantRpc.EndExecutionRequest(
                  route.environmentId(), route.daemonInstanceId().toString(), route.owner()),
              Duration.ofSeconds(15));
      if (!ack.applied()) {
        log.warn(
            "execution grants will lapse after daemon control loss executionId={} environmentId={}",
            executionId,
            route.environmentId());
      }
      return true;
    } catch (IOException unavailable) {
      // Missing node registration alone is transient. Only abandon the old RPC once the
      // original Daemon lease has expired or moved; never redirect it to the new owner.
      if (!nodes.hasLiveLease(
          EnvironmentId.of(route.environmentId()), route.ownerNodeId(), route.daemonInstanceId())) {
        return true;
      }
      log.warn(
          "execution grant revocation owner unavailable executionId={} environmentId={}",
          executionId,
          route.environmentId());
      return false;
    }
  }

  @PreDestroy
  @Override
  public void close() {
    lock.lock();
    try {
      lifecycleWorker.shutdown();
    } finally {
      lock.unlock();
    }
    executionGrants.forEach(
        (executionId, routes) ->
            routes.forEach(
                route -> {
                  try {
                    endExecutionGrant(executionId, route);
                  } catch (RuntimeException failure) {
                    log.warn(
                        "execution grant shutdown revocation failed executionId={} environmentId={} type={}",
                        executionId,
                        route.environmentId(),
                        failure.getClass().getSimpleName());
                  }
                }));
  }

  private static Grant makeGrant(
      String publicKey, String streamType, Long operationId, ByteString params) {
    byte[] subjectKey = RelayTypes.decodePublicKey(publicKey);
    GrantKey key =
        GrantKey.newBuilder()
            .setSubjectKey(ByteString.copyFrom(subjectKey))
            .setStreamType(streamType)
            .setReference(operationId.toString())
            .build();
    return Grant.newBuilder().setKey(key).setParams(params).build();
  }

  /** Only a routing lookup; callers must authorize the requested operation first. */
  public Daemon requireReadyDaemon(Long environmentId) {
    Daemon peer = readyDaemon(environmentId);
    if (peer == null) {
      throw DomainException.unavailable("ENVIRONMENT_OFFLINE", "Target Environment is offline");
    }
    return peer;
  }

  public boolean isCurrent(Daemon daemon) {
    return daemon.equals(readyDaemon(daemon.environmentId()));
  }

  private boolean execRegistered(
      Long executionId, Long controlId, Long operationId, Long source, Daemon target) {
    return operationLedger
        .authorized(operationId)
        .filter(
            op ->
                op.matches(Kind.EXEC, executionId, source, controlId)
                    && op.host().equals(target.environmentId())
                    && op.instance().equals(target.instanceId()))
        .isPresent();
  }

  private boolean copyRegistered(CopyScope scope, Long source, Daemon target) {
    return operationLedger
        .authorized(scope.operationId())
        .filter(op -> op.matches(Kind.COPY, scope.executionId(), source, scope.controlId()))
        .filter(
            op ->
                switch (scope.mode()) {
                  case "read" -> op.copyFrom().equals(target.environmentId())
                      && op.host().equals(scope.otherEndpointId());
                  case "upload" -> op.host().equals(target.environmentId())
                      && op.instance().equals(target.instanceId())
                      && op.copyFrom().equals(scope.otherEndpointId());
                  default -> false;
                })
        .isPresent();
  }

  private boolean daemonSupports(Daemon daemon, String capability) {
    return environmentRegistry.supportsReadyCapability(
        EnvironmentId.of(daemon.environmentId()), daemon.instanceId(), capability);
  }

  public Daemon readyDaemon(Long environment) {
    return jdbc.sql(
            """
        select daemon_instance_id, route_generation, daemon_public_key
          from environment_connection where environment_id=:id and status='READY'
           and lease_until > statement_timestamp() and %s
        """
                .formatted(EnvironmentRouteOwnerSql.eligible("environment_connection")))
        .param("id", environment)
        .query(
            (rs, row) ->
                new Daemon(
                    environment,
                    rs.getObject("daemon_instance_id", UUID.class),
                    rs.getObject("route_generation", UUID.class),
                    RelayTypes.encodePublicKey(rs.getBytes("daemon_public_key"))))
        .optional()
        .orElse(null);
  }
}
