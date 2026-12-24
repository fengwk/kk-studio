package fun.fengwk.kkstudio.platform.orchestration.relay;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.protocol.EndToEndOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileReply;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileSkillGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileStreamGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.SkillInventory;
import fun.fengwk.kkstudio.platform.daemon.protocol.SkillPackage;
import fun.fengwk.kkstudio.platform.daemon.protocol.SkillSyncPlan;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayBridge;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentSkillSync;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentSkillSync.Installed;
import fun.fengwk.kkstudio.platform.environment.preparation.SkillPlanSource;
import fun.fengwk.kkstudio.platform.environment.preparation.SkillPlanSource.Asset;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.orchestration.RelayGrants;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Lists and synchronizes the skills installed on an Environment. The node that owns the Daemon
 * connection is the Noise peer and reads the packages from storage; other nodes only forward the
 * request.
 */
@Slf4j
public class SkillRelay implements EnvironmentSkillSync {

  record Request(
      UUID environmentId, UUID daemonInstanceId, List<UUID> required, boolean refreshInstalled) {}

  record ListRequest(UUID environmentId, UUID daemonInstanceId) {}

  record Response(List<Installed> installed) {}

  /** What Studio does with an admitted skill stream. */
  @FunctionalInterface
  private interface Exchange {
    List<Installed> run(MuxStream file, ReadDeadline deadline) throws IOException;
  }

  static final String NOT_ALLOWED = "SKILL_NOT_ALLOWED";
  static final String INSTALL_FAILED = "SKILL_INSTALL_FAILED";
  static final String PACKAGE_INVALID = "SKILL_PACKAGE_INVALID";
  static final String PACKAGE_UNAVAILABLE = "SKILL_PACKAGE_UNAVAILABLE";
  static final String UNSUPPORTED = "SKILL_SYNC_UNSUPPORTED";
  static final String TIMEOUT = "SKILL_SYNC_TIMEOUT";
  static final String UNAVAILABLE = "SKILL_SYNC_UNAVAILABLE";

  private static final Duration SYNC_TIMEOUT = Duration.ofMinutes(3);
  private static final Duration LIST_TIMEOUT = Duration.ofSeconds(30);
  // Leaves the owner time to report its own timeout.
  private static final Duration RPC_MARGIN = Duration.ofSeconds(30);
  private static final int MAX_MESSAGE_BYTES = 4 * 1024 * 1024;
  private static final long MAX_PACKAGE_BYTES = 17L * 1024 * 1024;
  private static final int MAX_NAME_CODE_POINTS = 128;
  private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
  private static final Pattern ERROR_CODE = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");

  static final NodeRpc.Procedure<Request, Response> SYNC =
      new NodeRpc.Procedure<>(
          "skill-relay.sync",
          Request.class,
          Response.class,
          MAX_MESSAGE_BYTES,
          2 * MAX_MESSAGE_BYTES,
          SYNC_TIMEOUT.plus(RPC_MARGIN));

  static final NodeRpc.Procedure<ListRequest, Response> LIST =
      new NodeRpc.Procedure<>(
          "skill-relay.list",
          ListRequest.class,
          Response.class,
          1024,
          2 * MAX_MESSAGE_BYTES,
          LIST_TIMEOUT.plus(RPC_MARGIN));

  private final EnvironmentHostRoutes routes;
  private final NodeRpc rpc;
  private final EnvironmentRegistry registry;
  private final EnvironmentRepository environments;
  private final RelayGrants grants;
  private final ObjectProvider<EnvironmentDaemonServer> daemonServer;
  private final RelayTarget target;
  private final StudioNoiseKeys keys;
  private final StorageBlobContentService blobs;
  private final SkillPlanSource plans;
  private final ScheduledExecutorService timers;
  private final Duration timeout;

  @Autowired
  SkillRelay(
      EnvironmentHostRoutes routes,
      NodeRpc rpc,
      EnvironmentRegistry registry,
      EnvironmentRepository environments,
      RelayGrants grants,
      ObjectProvider<EnvironmentDaemonServer> daemonServer,
      RelayTarget target,
      StudioNoiseKeys keys,
      StorageBlobContentService blobs,
      SkillPlanSource plans,
      @Qualifier("relayTimers") ScheduledExecutorService timers) {
    this(
        routes,
        rpc,
        registry,
        environments,
        grants,
        daemonServer,
        target,
        keys,
        blobs,
        plans,
        timers,
        SYNC_TIMEOUT);
  }

  SkillRelay(
      EnvironmentHostRoutes routes,
      NodeRpc rpc,
      EnvironmentRegistry registry,
      EnvironmentRepository environments,
      RelayGrants grants,
      ObjectProvider<EnvironmentDaemonServer> daemonServer,
      RelayTarget target,
      StudioNoiseKeys keys,
      StorageBlobContentService blobs,
      SkillPlanSource plans,
      ScheduledExecutorService timers,
      Duration timeout) {
    this.routes = routes;
    this.rpc = rpc;
    this.registry = registry;
    this.environments = environments;
    this.grants = grants;
    this.daemonServer = daemonServer;
    this.target = target;
    this.keys = keys;
    this.blobs = blobs;
    this.plans = plans;
    this.timers = timers;
    this.timeout = timeout;
    rpc.register(SYNC, this::serveSync);
    rpc.register(LIST, this::serveList);
  }

  /**
   * Install missing or outdated required skills and delete those no longer allowed.
   *
   * @param refreshInstalled also update skills that are already installed and still allowed
   * @return the final installations: only allowed skills, with every required one up to date
   */
  @Override
  public List<Installed> sync(HostStamp stamp, List<UUID> required, boolean refreshInstalled) {
    Objects.requireNonNull(stamp, "stamp");
    List<UUID> requested = List.copyOf(required);
    ClusterOwnerRoute route = route(stamp);
    return route.local()
        ? syncOnOwner(stamp, requested, refreshInstalled)
        : callOwner(
            route,
            stamp,
            SYNC,
            new Request(
                stamp.environmentId().value(),
                stamp.daemonInstanceId(),
                requested,
                refreshInstalled));
  }

  /** List the complete installations on the Environment without changing anything. */
  public List<Installed> installed(HostStamp stamp) {
    Objects.requireNonNull(stamp, "stamp");
    ClusterOwnerRoute route = route(stamp);
    return route.local()
        ? listOnOwner(stamp)
        : callOwner(
            route,
            stamp,
            LIST,
            new ListRequest(stamp.environmentId().value(), stamp.daemonInstanceId()));
  }

  private ClusterOwnerRoute route(HostStamp stamp) {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Skill streams must run outside a transaction scope");
    }
    return routes.route(stamp);
  }

  private <Q> List<Installed> callOwner(
      ClusterOwnerRoute route,
      HostStamp stamp,
      NodeRpc.Procedure<Q, Response> procedure,
      Q request) {
    Response response;
    try {
      response = rpc.call(route.nodeInstanceId(), procedure, request, procedure.incomingTimeout());
    } catch (NodeRpc.Failure failure) {
      throw ownerFailure(failure);
    } catch (IOException failure) {
      throw DomainException.unavailable(
          UNAVAILABLE, "Environment owner did not complete the skill request", failure);
    }
    if (response.installed() == null) {
      throw DomainException.unavailable(
          UNAVAILABLE, "Environment owner returned an invalid skill result");
    }
    routes.requireCurrent(stamp);
    return List.copyOf(response.installed());
  }

  private Response serveSync(UUID peer, Request request) throws IOException {
    if (request.required() == null || request.required().stream().anyMatch(Objects::isNull)) {
      throw incompleteRequest();
    }
    HostStamp stamp = stamp(request.environmentId(), request.daemonInstanceId());
    return respond(() -> syncOnOwner(stamp, request.required(), request.refreshInstalled()));
  }

  private Response serveList(UUID peer, ListRequest request) throws IOException {
    HostStamp stamp = stamp(request.environmentId(), request.daemonInstanceId());
    return respond(() -> listOnOwner(stamp));
  }

  private static HostStamp stamp(UUID environmentId, UUID daemonInstanceId) throws NodeRpc.Failure {
    if (environmentId == null || daemonInstanceId == null) {
      throw incompleteRequest();
    }
    return new HostStamp(new EnvironmentId(environmentId), daemonInstanceId);
  }

  private static NodeRpc.Failure incompleteRequest() {
    return new NodeRpc.Failure(UNAVAILABLE, "Skill request is incomplete");
  }

  private static Response respond(Supplier<List<Installed>> operation) throws NodeRpc.Failure {
    try {
      return new Response(operation.get());
    } catch (DomainException failure) {
      String code = failure.reason() == null ? failure.code().code() : failure.reason();
      throw new NodeRpc.Failure(code, failure.getMessage());
    }
  }

  private static DomainException ownerFailure(NodeRpc.Failure failure) {
    String code = failure.code();
    String message = failure.getMessage();
    return switch (code) {
      case EnvironmentHostQueries.HOST_PREPARATION_STALE -> EnvironmentHostQueries.stale(message);
      case NOT_ALLOWED -> DomainException.forbidden(code, message);
      case INSTALL_FAILED, PACKAGE_INVALID -> DomainException.conflict(code, message);
      case EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE,
          PACKAGE_UNAVAILABLE,
          UNSUPPORTED,
          TIMEOUT,
          UNAVAILABLE -> DomainException.unavailable(code, message);
      default -> DomainException.unavailable(
          UNAVAILABLE, "Environment owner could not synchronize skills", failure);
    };
  }

  private List<Installed> syncOnOwner(
      HostStamp stamp, List<UUID> required, boolean refreshInstalled) {
    UUID environmentId = stamp.environmentId().value();
    return runOnOwner(
        stamp,
        timeout,
        (file, deadline) -> synchronize(file, environmentId, required, refreshInstalled, deadline));
  }

  private List<Installed> listOnOwner(HostStamp stamp) {
    return runOnOwner(
        stamp,
        timeout.compareTo(LIST_TIMEOUT) < 0 ? timeout : LIST_TIMEOUT,
        (file, deadline) -> list(file));
  }

  private List<Installed> runOnOwner(HostStamp stamp, Duration limit, Exchange exchange) {
    ReadDeadline deadline = ReadDeadline.after(limit);
    routes.requireLocal(stamp);
    UUID environmentId = stamp.environmentId().value();
    // Only a Daemon whose file capability matches this Studio's version has it enabled.
    if (!registry.supportsReadyCapability(
        stamp.environmentId(), stamp.daemonInstanceId(), "file")) {
      throw DomainException.unavailable(
          UNSUPPORTED, "The Environment Daemon does not support this version of file transfer");
    }
    Daemon daemon = grants.readyDaemon(environmentId);
    if (daemon == null || !daemon.instanceId().equals(stamp.daemonInstanceId())) {
      throw EnvironmentHostQueries.stale("Prepared Environment host is no longer READY");
    }
    Environment environment = environments.getById(environmentId);
    EnvironmentDaemonServer server = daemonServer.getIfAvailable();
    if (environment == null || environment.getOwnerUserId() == null || server == null) {
      throw EnvironmentHostQueries.unavailable("Environment is not available on its owner node");
    }

    UUID reference = UUID.randomUUID();
    var grantOwner = new DaemonGrantRegistry.Owner(environment.getOwnerUserId(), null, reference);
    byte[] studioKey = keys.publicKey();
    Grant grant =
        Grant.newBuilder()
            .setKey(
                GrantKey.newBuilder()
                    .setSubjectKey(ByteString.copyFrom(studioKey))
                    .setStreamType("file")
                    .setReference(reference.toString()))
            .setParams(
                FileStreamGrant.newBuilder()
                    .setSkill(FileSkillGrant.getDefaultInstance())
                    .build()
                    .toByteString())
            .build();
    DaemonGrantRegistry grantRegistry = server.grantRegistry();
    String instanceId = stamp.daemonInstanceId().toString();
    try {
      grantRegistry
          .upsert(stamp.environmentId(), instanceId, grantOwner, grant)
          .toCompletableFuture()
          .join();
    } catch (CompletionException | IllegalStateException failure) {
      throw DomainException.unavailable(
          UNAVAILABLE, "The Environment Daemon did not accept the skill request", failure);
    }
    List<Installed> installed;
    try {
      installed =
          openStream(daemon, reference, RelayTypes.encodePublicKey(studioKey), exchange, deadline);
    } finally {
      revoke(grantRegistry, stamp, grantOwner, grant.getKey());
    }
    routes.requireLocal(stamp);
    return installed;
  }

  private static void revoke(
      DaemonGrantRegistry registry,
      HostStamp stamp,
      DaemonGrantRegistry.Owner owner,
      GrantKey key) {
    // Stop renewal even if the revocation cannot be delivered.
    registry.setHolderPresent(owner, false);
    try {
      registry
          .revoke(
              stamp.environmentId(),
              stamp.daemonInstanceId().toString(),
              entry -> entry.owner().equals(owner) && entry.grant().getKey().equals(key))
          .whenComplete(
              (ignored, failure) -> {
                if (failure != null) {
                  log.warn(
                      "Skill grant revocation failed reference={}", key.getReference(), failure);
                }
              });
    } catch (IllegalStateException disconnected) {
      log.warn("Skill grant will lapse after Daemon disconnect reference={}", key.getReference());
    }
  }

  private List<Installed> openStream(
      Daemon daemon, UUID reference, String studioKey, Exchange exchange, ReadDeadline deadline) {
    // Admission is by Studio's key: concurrent Studio streams replace the connection grant's owner.
    var admission =
        new RelayTarget.RelayAdmission(
            daemon.environmentId(), daemon.instanceId(), null, daemon.environmentId(), studioKey);
    RelayTarget.AdmissionResult opened;
    try {
      opened = target.openAcknowledged(admission);
    } catch (IOException failure) {
      throw connectionFailure(deadline, "", failure);
    }
    if (opened.failure() != null) {
      if (opened.failure() == RelayTarget.AdmissionFailure.TARGET_CHANGED) {
        throw EnvironmentHostQueries.stale("The Environment Daemon changed");
      }
      throw DomainException.unavailable(
          UNAVAILABLE, "The Environment Daemon is not reachable for skills");
    }
    try (var carrier = opened) {
      // Closing the carrier ends every blocked Mux operation above it.
      var expiry =
          timers.schedule(
              () -> RelayBridge.close(carrier),
              Math.max(deadline.remainingNanos(), 0),
              TimeUnit.NANOSECONDS);
      try (var session =
          MuxSession.initiateNoise(
              carrier,
              keys.privateKey(),
              RelayTypes.decodePublicKey(daemon.publicKey()),
              new byte[0])) {
        session.awaitReady();
        EndToEndOpen open =
            EndToEndOpen.newBuilder()
                .setReference(reference.toString())
                .setParams(FileOpen.newBuilder().setMode("skill-sync").build().toByteString())
                .build();
        try (var file = session.open("file", 2, open.toByteArray())) {
          return exchange.run(file, deadline);
        }
      } finally {
        expiry.cancel(false);
      }
    } catch (IOException failure) {
      throw connectionFailure(deadline, "", failure);
    }
  }

  private List<Installed> synchronize(
      MuxStream file,
      UUID environmentId,
      List<UUID> required,
      boolean refreshInstalled,
      ReadDeadline deadline)
      throws IOException {
    Map<UUID, Installed> before = firstInventory(file);
    // Read under that lock, so a synchronization that waited cannot apply an outdated list.
    Map<UUID, Asset> allowed =
        plans.allowed(environmentId).stream()
            .collect(Collectors.toMap(Asset::id, Function.identity()));
    Set<UUID> wanted = new HashSet<>(required);
    for (UUID id : required) {
      if (!allowed.containsKey(id)) {
        throw DomainException.forbidden(
            NOT_ALLOWED, "Skill " + label(id, before, allowed) + " is not allowed here");
      }
    }
    if (refreshInstalled) {
      before.keySet().stream().filter(allowed::containsKey).forEach(wanted::add);
    }
    List<Asset> install =
        wanted.stream()
            .map(allowed::get)
            .filter(asset -> !matches(asset, before.get(asset.id())))
            .sorted(Comparator.comparing(asset -> asset.id().toString()))
            .toList();
    SkillSyncPlan.Builder plan = SkillSyncPlan.newBuilder();
    before.keySet().stream()
        .filter(allowed::containsKey)
        .map(UUID::toString)
        .sorted()
        .forEach(plan::addRetainIds);
    for (Asset asset : install) {
      requireValidPackage(asset);
      plan.addInstall(
          SkillPackage.newBuilder()
              .setId(asset.id().toString())
              .setSha256(asset.sha256())
              .setSize(asset.size())
              .setName(asset.name()));
    }
    writeMessage(file.output(), plan.build());
    for (Asset asset : install) {
      sendPackage(asset, file.output(), deadline);
    }
    file.output().close();

    SkillInventory result = readInventory(file.input());
    if (file.input().read() != -1) {
      throw invalidInventory();
    }
    Map<UUID, Installed> after = installed(result);
    if (!result.getFailedId().isEmpty() || !result.getErrorCode().isEmpty()) {
      throw daemonFailure(result, before, allowed);
    }
    for (UUID id : after.keySet()) {
      if (!allowed.containsKey(id)) {
        throw DomainException.conflict(
            INSTALL_FAILED, "Skill " + label(id, before, after, allowed) + " was not removed");
      }
    }
    for (UUID id : wanted) {
      if (!matches(allowed.get(id), after.get(id))) {
        throw DomainException.conflict(
            INSTALL_FAILED, "Skill " + allowed.get(id).name() + " was not installed");
      }
    }
    return List.copyOf(after.values());
  }

  /** FIN in place of a plan ends the stream before the Daemon retains, deletes or installs. */
  private static List<Installed> list(MuxStream file) throws IOException {
    Map<UUID, Installed> installed = firstInventory(file);
    file.output().close();
    if (file.input().read() != -1) {
      throw invalidInventory();
    }
    return List.copyOf(installed.values());
  }

  private static Map<UUID, Installed> firstInventory(MuxStream file) throws IOException {
    // The Daemon acknowledges once it holds the Environment's skill lock.
    if (!"READY".equals(FileReply.parseFrom(file.awaitAcknowledgment()).getStatus())) {
      throw DomainException.unavailable(
          UNAVAILABLE, "The Environment Daemon refused the skill request");
    }
    SkillInventory inventory = readInventory(file.input());
    if (!inventory.getFailedId().isEmpty() || !inventory.getErrorCode().isEmpty()) {
      throw invalidInventory();
    }
    return installed(inventory);
  }

  private static boolean matches(Asset asset, Installed installed) {
    return installed != null
        && installed.size() == asset.size()
        && installed.sha256().equals(asset.sha256());
  }

  private static void requireValidPackage(Asset asset) {
    if (!validMetadata(asset.name(), asset.sha256(), asset.size()) || asset.blobId() == null) {
      throw DomainException.conflict(
          PACKAGE_INVALID, "The stored package of skill " + asset.name() + " is invalid");
    }
  }

  /** The Daemon drops the stream on metadata it does not accept, so the same limits apply here. */
  private static boolean validMetadata(String name, String sha256, long size) {
    return name != null
        && !name.isEmpty()
        && name.equals(name.strip())
        && name.codePointCount(0, name.length()) <= MAX_NAME_CODE_POINTS
        && name.codePoints().noneMatch(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029)
        && sha256 != null
        && SHA256.matcher(sha256).matches()
        && size > 0
        && size <= MAX_PACKAGE_BYTES;
  }

  private void sendPackage(Asset asset, OutputStream output, ReadDeadline deadline) {
    try {
      blobs.withBlobStream(
          asset.blobId(),
          deadline,
          content -> {
            copyPackage(asset, content, output);
            return null;
          });
    } catch (SendFailure failure) {
      throw connectionFailure(deadline, " while sending skill " + asset.name(), failure.getCause());
    } catch (RuntimeException failure) {
      if (failure instanceof DomainException domain && PACKAGE_INVALID.equals(domain.reason())) {
        throw failure;
      }
      throw DomainException.unavailable(
          PACKAGE_UNAVAILABLE,
          "The stored package of skill " + asset.name() + " could not be read",
          failure);
    }
  }

  private static void copyPackage(Asset asset, InputStream content, OutputStream output) {
    MessageDigest digest = sha256();
    byte[] buffer = new byte[64 * 1024];
    long remaining = asset.size();
    boolean complete;
    try {
      while (remaining > 0) {
        int count = content.read(buffer, 0, (int) Math.min(buffer.length, remaining));
        if (count < 0) {
          break;
        }
        digest.update(buffer, 0, count);
        try {
          output.write(buffer, 0, count);
        } catch (IOException failure) {
          throw new SendFailure(failure);
        }
        remaining -= count;
      }
      complete = remaining == 0 && content.read() == -1;
    } catch (IOException failure) {
      throw DomainException.unavailable(
          PACKAGE_UNAVAILABLE,
          "The stored package of skill " + asset.name() + " could not be read",
          failure);
    }
    if (!complete || !HexFormat.of().formatHex(digest.digest()).equals(asset.sha256())) {
      throw DomainException.conflict(
          PACKAGE_INVALID,
          "The stored package of skill " + asset.name() + " does not match its size or SHA-256");
    }
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  private static DomainException connectionFailure(
      ReadDeadline deadline, String detail, Throwable cause) {
    return deadline.isExpired()
        ? DomainException.unavailable(TIMEOUT, "The skill request timed out" + detail, cause)
        : DomainException.unavailable(
            UNAVAILABLE, "The connection to the Environment Daemon failed" + detail, cause);
  }

  private static DomainException daemonFailure(
      SkillInventory result, Map<UUID, Installed> before, Map<UUID, Asset> allowed) {
    String code = result.getErrorCode();
    if (!ERROR_CODE.matcher(code).matches()) {
      throw invalidInventory();
    }
    if (result.getFailedId().isEmpty()) {
      return DomainException.conflict(
          INSTALL_FAILED, "The Environment Daemon could not synchronize its skills: " + code);
    }
    UUID id = canonicalUuid(result.getFailedId());
    if (id == null) {
      throw invalidInventory();
    }
    return DomainException.conflict(
        INSTALL_FAILED,
        "The Environment Daemon could not synchronize skill "
            + label(id, before, allowed)
            + ": "
            + code);
  }

  private static String label(UUID id, Map<UUID, Installed> before, Map<UUID, Asset> allowed) {
    return label(id, before, Map.of(), allowed);
  }

  /** The skill's name, or its ID when neither Studio's list nor the Daemon names it. */
  private static String label(
      UUID id, Map<UUID, Installed> before, Map<UUID, Installed> after, Map<UUID, Asset> allowed) {
    if (allowed.containsKey(id)) {
      return allowed.get(id).name();
    }
    Installed installed = before.getOrDefault(id, after.get(id));
    return installed == null ? id.toString() : installed.name();
  }

  private static Map<UUID, Installed> installed(SkillInventory inventory) {
    Map<UUID, Installed> installed = new LinkedHashMap<>();
    for (SkillPackage item : inventory.getInstalledList()) {
      UUID id = canonicalUuid(item.getId());
      if (id == null
          || !item.getUnknownFields().asMap().isEmpty()
          || !validMetadata(item.getName(), item.getSha256(), item.getSize())
          || installed.put(id, new Installed(id, item.getName(), item.getSha256(), item.getSize()))
              != null) {
        throw invalidInventory();
      }
    }
    return installed;
  }

  // An empty inventory or plan encodes to zero bytes, which MuxMessages does not accept.
  private static void writeMessage(OutputStream output, Message message) throws IOException {
    byte[] body = message.toByteArray();
    if (body.length > MAX_MESSAGE_BYTES) {
      throw DomainException.unavailable(
          UNAVAILABLE, "The skill synchronization plan exceeds its size limit");
    }
    output.write(ByteBuffer.allocate(4).putInt(body.length).array());
    output.write(body);
  }

  private static SkillInventory readInventory(InputStream input) throws IOException {
    byte[] header = input.readNBytes(4);
    if (header.length != 4) {
      throw new EOFException("Missing skill inventory");
    }
    long length = Integer.toUnsignedLong(ByteBuffer.wrap(header).getInt());
    if (length > MAX_MESSAGE_BYTES) {
      throw invalidInventory();
    }
    byte[] body = input.readNBytes((int) length);
    if (body.length != length) {
      throw new EOFException("Truncated skill inventory");
    }
    try {
      SkillInventory inventory = SkillInventory.parseFrom(body);
      if (inventory.getUnknownFields().asMap().isEmpty()) {
        return inventory;
      }
    } catch (InvalidProtocolBufferException malformed) {
      // Reported below without echoing Daemon data.
    }
    throw invalidInventory();
  }

  private static DomainException invalidInventory() {
    return DomainException.unavailable(
        UNAVAILABLE, "The Environment Daemon returned an invalid skill inventory");
  }

  private static UUID canonicalUuid(String value) {
    try {
      UUID parsed = UUID.fromString(value);
      return parsed.toString().equals(value) ? parsed : null;
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  /** Separates a broken Daemon stream from a failed storage read inside the blob callback. */
  private static final class SendFailure extends RuntimeException {
    SendFailure(IOException cause) {
      super(cause);
    }
  }
}
