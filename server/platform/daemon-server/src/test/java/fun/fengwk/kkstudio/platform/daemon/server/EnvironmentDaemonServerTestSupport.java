package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.ResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCall;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityDescriptor;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.platform.daemon.DaemonCapabilityConfigurationStatus;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonPresignedPut;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.daemon.DaemonRuntimeSnapshot;
import fun.fengwk.kkstudio.platform.daemon.DaemonRuntimeStatus;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdateProgress;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdateResult;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.localturn.AgentTurnSubscription;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentAgentTurnStreams;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnEvent;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.Architecture;
import fun.fengwk.kkstudio.platform.daemon.protocol.Cancelled;
import fun.fengwk.kkstudio.platform.daemon.protocol.Completed;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.DaemonConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.Error;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionExited;
import fun.fengwk.kkstudio.platform.daemon.protocol.Failed;
import fun.fengwk.kkstudio.platform.daemon.protocol.Heartbeat;
import fun.fengwk.kkstudio.platform.daemon.protocol.HostInfo;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeAction;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeCommand;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.ImageInputTier;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.protocol.OperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.protocol.Progress;
import fun.fengwk.kkstudio.platform.daemon.protocol.Ready;
import fun.fengwk.kkstudio.platform.daemon.protocol.RecoverNotFound;
import fun.fengwk.kkstudio.platform.daemon.protocol.ResourceUploadCommit;
import fun.fengwk.kkstudio.platform.daemon.protocol.ResourceUploadRequest;
import fun.fengwk.kkstudio.platform.daemon.protocol.RuntimeStatus;
import fun.fengwk.kkstudio.platform.daemon.protocol.Started;
import fun.fengwk.kkstudio.platform.daemon.protocol.UpdatePhase;
import fun.fengwk.kkstudio.platform.daemon.protocol.UpdateResult;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** 核心测试的内存基座：可控 fake control channel / lease store，以及握手与 protobuf 帧构造辅助。 */
final class EnvironmentDaemonServerTestSupport {

  static final EnvironmentId ENVIRONMENT_ID =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  static final EnvironmentId OTHER_ENVIRONMENT_ID =
      EnvironmentId.parse("22222222-2222-2222-2222-222222222222");
  static final UUID CALL_ONE = new UUID(0L, 9101L);
  static final UUID CALL_TWO = new UUID(0L, 9102L);
  static final String TOKEN = "registration-token";
  static final String OTHER_TOKEN = "other-token";

  static final String INSTANCE_ID = "33333333-3333-3333-3333-333333333333";
  static final String OTHER_INSTANCE_ID = "44444444-4444-4444-4444-444444444444";
  static final UUID ROUTE_GENERATION = UUID.fromString("55555555-5555-5555-5555-555555555555");
  static final byte[] PEER_STATIC = new byte[32];
  static final String DAEMON_VERSION = "1.0.9";

  static final DaemonReadyMetadata READY_METADATA =
      new DaemonReadyMetadata(
          DAEMON_VERSION,
          new DaemonHostInfo(
              DaemonOperatingSystem.LINUX,
              "Asia/Shanghai",
              "dev",
              "/home/dev",
              "/tmp/kk-studio",
              "amd64"));

  static final long MAX_RESOURCE_BYTES = 16L * 1024 * 1024;

  private EnvironmentDaemonServerTestSupport() {}

  @SuppressWarnings("unchecked")
  private static <T extends Throwable> void sneakyThrow(Throwable t) throws T {
    throw (T) t;
  }

  static void throwUnchecked(Throwable failure) {
    sneakyThrow(failure);
  }

  static Envelope readyEnvelope(long revision, DaemonRuntimeStatus status) {
    return readyEnvelope(ENVIRONMENT_ID, revision, status);
  }

  static Envelope readyEnvelope(
      EnvironmentId environmentId, long revision, DaemonRuntimeStatus status) {
    return readyEnvelope(environmentId, revision, status, OperatingSystem.LINUX);
  }

  static Envelope readyEnvelope(
      EnvironmentId environmentId, long revision, DaemonRuntimeStatus status, OperatingSystem os) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.READY)
        .setEnvironmentId(environmentId.value().toString())
        .setReady(
            Ready.newBuilder()
                .setDaemonVersion(DAEMON_VERSION)
                .setHostInfo(
                    HostInfo.newBuilder()
                        .setOperatingSystem(os)
                        .setTimeZone("Asia/Shanghai")
                        .setUserName("dev")
                        .setHomeDirectory("/home/dev")
                        .setTempDirectory("/tmp/kk-studio")
                        .setArchitecture(Architecture.AMD64)
                        .build())
                .setRuntimeStatus(
                    DaemonProtoFixtures.runtimeSnapshot(
                        new DaemonRuntimeSnapshot(revision, status)))
                .build())
        .build();
  }

  static Envelope heartbeatEnvelope() {
    return heartbeatEnvelope(ENVIRONMENT_ID, 1L, new DaemonRuntimeStatus(DAEMON_VERSION, null));
  }

  static Envelope heartbeatEnvelope(long revision, DaemonRuntimeStatus status) {
    return heartbeatEnvelope(ENVIRONMENT_ID, revision, status);
  }

  static Envelope heartbeatEnvelope(
      EnvironmentId environmentId, long revision, DaemonRuntimeStatus status) {
    Heartbeat heartbeat =
        Heartbeat.newBuilder()
            .setRuntimeStatus(
                DaemonProtoFixtures.runtimeSnapshot(new DaemonRuntimeSnapshot(revision, status)))
            .build();
    return Envelope.newBuilder()
        .setMessageType(MessageType.HEARTBEAT)
        .setEnvironmentId(environmentId.value().toString())
        .setHeartbeat(heartbeat)
        .build();
  }

  static Envelope runtimeStatusEnvelope(long revision, DaemonRuntimeStatus status) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.RUNTIME_STATUS)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setRuntimeStatus(
            RuntimeStatus.newBuilder()
                .setRuntimeStatus(
                    DaemonProtoFixtures.runtimeSnapshot(
                        new DaemonRuntimeSnapshot(revision, status)))
                .build())
        .build();
  }

  static Envelope runtimeStatusEnvelope(
      long revision, String daemonVersion, String targetVersion, Long downloadedBytes) {
    DaemonUpdateProgress progress =
        targetVersion == null
            ? null
            : new DaemonUpdateProgress(targetVersion, downloadedBytes, null);
    return runtimeStatusEnvelope(revision, new DaemonRuntimeStatus(daemonVersion, progress));
  }

  static Envelope startedEnvelope(UUID invocationId) {
    return startedEnvelope(invocationId, false);
  }

  static Envelope startedEnvelope(String invocationId) {
    return startedEnvelope(UUID.fromString(invocationId), false);
  }

  static Envelope startedEnvelope(String invocationId, boolean replayed) {
    return startedEnvelope(UUID.fromString(invocationId), replayed);
  }

  static Envelope startedEnvelope(UUID invocationId, boolean replayed) {
    Started.Builder started = Started.newBuilder();
    if (replayed) {
      started.setReplayed(true);
    }
    return Envelope.newBuilder()
        .setMessageType(MessageType.STARTED)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setInvocationId(invocationId.toString())
        .setStarted(started.build())
        .build();
  }

  static Envelope progressEnvelope(UUID invocationId, String text) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.PROGRESS)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setInvocationId(invocationId.toString())
        .setProgress(
            Progress.newBuilder()
                .setResult(
                    DaemonProtoFixtures.capabilityResult(
                        new EnvironmentCapabilityResult(
                            invocationId.toString(),
                            List.of(new TextResultContent(text)),
                            false,
                            "{}")))
                .build())
        .build();
  }

  static Envelope progressEnvelope(String invocationId, String text) {
    return progressEnvelope(UUID.fromString(invocationId), text);
  }

  static Envelope completedEnvelope(UUID invocationId, String text) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.COMPLETED)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setInvocationId(invocationId.toString())
        .setCompleted(
            Completed.newBuilder()
                .setResult(
                    DaemonProtoFixtures.capabilityResult(
                        new EnvironmentCapabilityResult(
                            invocationId.toString(),
                            List.of(new TextResultContent(text)),
                            false,
                            "{}")))
                .build())
        .build();
  }

  static Envelope completedEnvelope(String invocationId, String text) {
    return completedEnvelope(UUID.fromString(invocationId), text);
  }

  static Envelope completedResourceEnvelope(
      UUID invocationId, ResourceRef uploaded, String preview) {
    List<ResultContent> contents = List.of(new ResourceResultContent(uploaded, preview));
    return Envelope.newBuilder()
        .setMessageType(MessageType.COMPLETED)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setInvocationId(invocationId.toString())
        .setCompleted(
            Completed.newBuilder()
                .setResult(
                    DaemonProtoFixtures.capabilityResult(
                        new EnvironmentCapabilityResult(
                            invocationId.toString(), contents, false, "{}")))
                .build())
        .build();
  }

  static Envelope completedResourceEnvelope(
      String invocationId, ResourceRef uploaded, String preview) {
    return completedResourceEnvelope(UUID.fromString(invocationId), uploaded, preview);
  }

  static Envelope completedResourceEnvelope(UUID invocationId, List<ResourceRef> uploadedList) {
    List<ResultContent> contents =
        uploadedList.stream()
            .map(ref -> (ResultContent) new ResourceResultContent(ref, null))
            .toList();
    return Envelope.newBuilder()
        .setMessageType(MessageType.COMPLETED)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setInvocationId(invocationId.toString())
        .setCompleted(
            Completed.newBuilder()
                .setResult(
                    DaemonProtoFixtures.capabilityResult(
                        new EnvironmentCapabilityResult(
                            invocationId.toString(), contents, false, "{}")))
                .build())
        .build();
  }

  static Envelope completedResourceEnvelope(String invocationId, List<ResourceRef> uploadedList) {
    return completedResourceEnvelope(UUID.fromString(invocationId), uploadedList);
  }

  static Envelope failedEnvelope(UUID invocationId, String message) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.FAILED)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setInvocationId(invocationId.toString())
        .setFailed(Failed.newBuilder().setMessage(message).build())
        .build();
  }

  static Envelope failedEnvelope(String invocationId, String message) {
    return failedEnvelope(UUID.fromString(invocationId), message);
  }

  static Envelope cancelledEnvelope(UUID invocationId) {
    return cancelledEnvelope(invocationId, "cancelled");
  }

  static Envelope cancelledEnvelope(UUID invocationId, String reason) {
    Cancelled.Builder cancelled = Cancelled.newBuilder();
    if (reason != null) {
      cancelled.setReason(reason);
    }
    return Envelope.newBuilder()
        .setMessageType(MessageType.CANCELLED)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setInvocationId(invocationId.toString())
        .setCancelled(cancelled.build())
        .build();
  }

  static Envelope cancelledEnvelope(String invocationId) {
    return cancelledEnvelope(UUID.fromString(invocationId));
  }

  static Envelope cancelledEnvelope(String invocationId, String reason) {
    return cancelledEnvelope(UUID.fromString(invocationId), reason);
  }

  static Envelope executionExitedEnvelope(UUID invocationId) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.EXECUTION_EXITED)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setInvocationId(invocationId.toString())
        .setExecutionExited(ExecutionExited.getDefaultInstance())
        .build();
  }

  static Envelope executionExitedEnvelope(String invocationId) {
    return executionExitedEnvelope(UUID.fromString(invocationId));
  }

  static Envelope recoverNotFoundEnvelope(UUID invocationId) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.RECOVER_NOT_FOUND)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setInvocationId(invocationId.toString())
        .setRecoverNotFound(RecoverNotFound.getDefaultInstance())
        .build();
  }

  static Envelope recoverNotFoundEnvelope(String invocationId) {
    return recoverNotFoundEnvelope(UUID.fromString(invocationId));
  }

  static Envelope resourceUploadRequestEnvelope(
      UUID invocationId, UUID uploadId, String name, long size) {
    return resourceUploadRequestEnvelope(
        invocationId,
        uploadId,
        "application/octet-stream",
        name,
        size,
        "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
  }

  static Envelope resourceUploadRequestEnvelope(
      String invocationId, UUID uploadId, String name, long size) {
    return resourceUploadRequestEnvelope(UUID.fromString(invocationId), uploadId, name, size);
  }

  static Envelope resourceUploadRequestEnvelope(
      UUID invocationId, UUID uploadId, String mediaType, String name, long size, String sha256) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.RESOURCE_UPLOAD_REQUEST)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setInvocationId(invocationId.toString())
        .setResourceUploadRequest(
            ResourceUploadRequest.newBuilder()
                .setTransferId(uploadId.toString())
                .setName(name)
                .setSize(size)
                .setSha256(sha256)
                .setMediaType(mediaType)
                .build())
        .build();
  }

  static Envelope resourceUploadRequestEnvelope(
      String invocationId, UUID uploadId, String mediaType, String name, long size, String sha256) {
    return resourceUploadRequestEnvelope(
        UUID.fromString(invocationId), uploadId, mediaType, name, size, sha256);
  }

  static Envelope resourceUploadCommitEnvelope(
      UUID invocationId, UUID uploadId, ResourceRef uploaded) {
    return resourceUploadCommitEnvelope(
        invocationId,
        uploadId,
        uploaded.blobUploadId() != null ? uploaded.blobUploadId() : uploadId);
  }

  static Envelope resourceUploadCommitEnvelope(
      String invocationId, UUID uploadId, ResourceRef uploaded) {
    return resourceUploadCommitEnvelope(UUID.fromString(invocationId), uploadId, uploaded);
  }

  static Envelope resourceUploadCommitEnvelope(UUID invocationId, UUID transferId, UUID uploadId) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.RESOURCE_UPLOAD_COMMIT)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setInvocationId(invocationId.toString())
        .setResourceUploadCommit(
            ResourceUploadCommit.newBuilder()
                .setTransferId(transferId.toString())
                .setUploadId(uploadId.toString())
                .build())
        .build();
  }

  static Envelope resourceUploadCommitEnvelope(
      String invocationId, UUID transferId, UUID uploadId) {
    return resourceUploadCommitEnvelope(UUID.fromString(invocationId), transferId, uploadId);
  }

  static Envelope errorEnvelope(String message) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.ERROR)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setError(Error.newBuilder().setMessage(message).build())
        .build();
  }

  static IdeCommand ideCommand(String viewId) {
    return IdeCommand.newBuilder().setAction(IdeAction.OPEN_VIEW).setViewId(viewId).build();
  }

  static IdeResult ideResult(String viewId, long epoch, String dir, String workspace) {
    return IdeResult.newBuilder()
        .setOk(true)
        .setViewId(viewId)
        .setBindingEpoch(epoch)
        .setDirectory(dir)
        .setWorkspacePath(workspace)
        .build();
  }

  static Envelope ideResultEnvelope(
      UUID invocationId, boolean ok, String viewId, long epoch, String dir, String workspace) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.IDE_RESULT)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setInvocationId(invocationId.toString())
        .setIdeResult(ideResult(viewId, epoch, dir, workspace))
        .build();
  }

  static Envelope updateResultEnvelope(UUID operationId, boolean ok, String message) {
    return updateResultEnvelope(
        operationId, ok ? UpdatePhase.UPDATE_PREPARED : UpdatePhase.UPDATE_FAILED, message);
  }

  static Envelope updateResultEnvelope(UUID operationId, UpdatePhase phase, String message) {
    UpdateResult.Builder builder =
        UpdateResult.newBuilder().setOperationId(operationId.toString()).setPhase(phase);
    if (message != null) {
      builder.setMessage(message);
    }
    return Envelope.newBuilder()
        .setMessageType(MessageType.UPDATE_RESULT)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setUpdateResult(builder.build())
        .build();
  }

  static EnvironmentCapabilityExecutionRequest capabilityRequest(UUID callId) {
    EnvironmentCapabilityDescriptor descriptor =
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_READ);
    return new EnvironmentCapabilityExecutionRequest(
        descriptor,
        new EnvironmentCapabilityCall(callId.toString(), "{\"path\":\"/srv/repo/README.md\"}"),
        Duration.ofSeconds(5),
        null,
        null,
        "1080P");
  }

  static DaemonRegistration registration(
      EnvironmentId environmentId, String token, String instanceId) {
    return new DaemonRegistration(
        environmentId, token, UUID.fromString(instanceId), PEER_STATIC, ROUTE_GENERATION);
  }

  static final class Fixture {

    final FakeLeaseStore leaseStore = new FakeLeaseStore();
    final FakeTicketService ticketService = new FakeTicketService();
    final List<EnvironmentId> readyNotifications = new ArrayList<>();
    final List<EnvironmentId> capabilitiesAppliedNotifications = new ArrayList<>();
    final List<Set<String>> appliedCapabilities = new ArrayList<>();
    final List<EnvironmentId> updateResultEnvironments = new ArrayList<>();
    final List<DaemonUpdateResult> updateResults = new ArrayList<>();
    final AtomicReference<EnvironmentServerSettings> settings =
        new AtomicReference<>(defaultSettings());
    final Map<EnvironmentId, EnvironmentConfigSnapshot> configs = new ConcurrentHashMap<>();
    final EnvironmentDaemonServer server;
    Throwable configLookupFailure;

    final Map<FakeControlChannel, DaemonSession> sessions = new ConcurrentHashMap<>();

    Throwable readyNotificationFailure;
    Throwable capabilitiesAppliedNotificationFailure;
    Throwable updateNotificationFailure;
    RuntimeException settingsFailure;
    volatile Consumer<EnvironmentId> configLookupHook;
    volatile ExecutionExitReceiptLookup exitReceiptLookup = (environmentId, invocationId) -> false;

    Fixture() {
      this(Runnable::run);
    }

    Fixture(EnvironmentId additionalEnvironmentId) {
      this();
      configs.put(additionalEnvironmentId, configSnapshot(additionalEnvironmentId, 0L));
      leaseStore.additionalEnvironmentId = additionalEnvironmentId;
    }

    Fixture(Executor configExecutor) {
      this(configExecutor, Clock.systemUTC());
    }

    Fixture(Executor configExecutor, Clock clock) {
      this(configExecutor, clock, null);
    }

    Fixture(Executor configExecutor, Clock clock, ExecutionCallHandler executionCallHandler) {
      configs.put(ENVIRONMENT_ID, configSnapshot(ENVIRONMENT_ID, 0L));
      configs.put(OTHER_ENVIRONMENT_ID, configSnapshot(OTHER_ENVIRONMENT_ID, 0L));
      this.server =
          new EnvironmentDaemonServer(
              leaseStore,
              this::findConfig,
              new EnvironmentSessionListener() {
                @Override
                public void onEnvironmentReady(EnvironmentId environmentId) {
                  if (readyNotificationFailure != null) {
                    throwUnchecked(readyNotificationFailure);
                  }
                  readyNotifications.add(environmentId);
                }

                @Override
                public void onEnvironmentCapabilitiesApplied(
                    EnvironmentId environmentId, Set<String> capabilities) {
                  if (capabilitiesAppliedNotificationFailure != null) {
                    throwUnchecked(capabilitiesAppliedNotificationFailure);
                  }
                  capabilitiesAppliedNotifications.add(environmentId);
                  appliedCapabilities.add(capabilities);
                }
              },
              (environmentId, result) -> {
                if (updateNotificationFailure != null) {
                  throwUnchecked(updateNotificationFailure);
                }
                updateResultEnvironments.add(environmentId);
                updateResults.add(result);
              },
              ticketService,
              () -> {
                if (settingsFailure != null) {
                  throw settingsFailure;
                }
                return settings.get();
              },
              configExecutor,
              (environmentId, invocationId) ->
                  exitReceiptLookup.isAcknowledged(environmentId, invocationId),
              clock,
              executionCallHandler);
    }

    private Optional<EnvironmentConfigSnapshot> findConfig(EnvironmentId environmentId) {
      Consumer<EnvironmentId> hook = configLookupHook;
      if (hook != null) {
        hook.accept(environmentId);
      }
      if (configLookupFailure != null) {
        throwUnchecked(configLookupFailure);
      }
      return Optional.ofNullable(configs.get(environmentId));
    }

    static EnvironmentConfigSnapshot configSnapshot(EnvironmentId environmentId, long version) {
      return new EnvironmentConfigSnapshot(
          version, DaemonConfiguration.newBuilder().setBashExecutable("/bin/bash").build());
    }

    private static EnvironmentServerSettings defaultSettings() {
      return new EnvironmentServerSettings(
          Duration.ofSeconds(60), 16L * 1024 * 1024, ImageInputTier.P720);
    }

    private static EnvironmentId environmentIdForToken(String token) {
      return OTHER_TOKEN.equals(token) ? OTHER_ENVIRONMENT_ID : ENVIRONMENT_ID;
    }

    static Set<String> enabledCapabilities() {
      var enabled = new HashSet<>(Set.of("file", "exec", "ide", "local-agent", "lsp"));
      capabilityDescriptors().forEach(descriptor -> enabled.add(descriptor.id().value()));
      return enabled;
    }

    FakeControlChannel openSession(String connectionId) {
      return openSession(connectionId, INSTANCE_ID, TOKEN);
    }

    FakeControlChannel openSession(String connectionId, String daemonInstanceId) {
      return openSession(connectionId, daemonInstanceId, TOKEN);
    }

    FakeControlChannel openSession(String connectionId, String daemonInstanceId, String token) {
      DaemonAdmission admission =
          server.admit(
              registration(environmentIdForToken(token), token, daemonInstanceId), () -> {});
      if (!(admission instanceof DaemonAdmission.Admitted admitted)) {
        throw new IllegalStateException("admission failed: " + admission);
      }
      FakeControlChannel channel = new FakeControlChannel(connectionId);
      DaemonSession session = server.open(admitted, channel, channel.ideStream);
      sessions.put(channel, session);
      return channel;
    }

    DaemonSession connectReady(
        EnvironmentId environmentId,
        String daemonInstanceId,
        DaemonControlChannel control,
        EnvironmentIdeStream ide) {
      DaemonAdmission admission =
          server.admit(registration(environmentId, TOKEN, daemonInstanceId), () -> {});
      if (!(admission instanceof DaemonAdmission.Admitted admitted)) {
        throw new IllegalStateException("admission failed: " + admission);
      }
      DaemonSession session = server.open(admitted, control, ide);
      session.receive(
          readyEnvelope(environmentId, 1L, new DaemonRuntimeStatus(DAEMON_VERSION, null)));
      session.applyCapabilities(control, enabledCapabilities());
      return session;
    }

    FakeControlChannel connectReady(String connectionId) {
      return connectReady(connectionId, INSTANCE_ID);
    }

    FakeControlChannel connectReady(String connectionId, String daemonInstanceId) {
      return connectReady(ENVIRONMENT_ID, connectionId, daemonInstanceId, TOKEN);
    }

    FakeControlChannel connectReady(
        EnvironmentId environmentId, String connectionId, String daemonInstanceId, String token) {
      for (Map.Entry<FakeControlChannel, DaemonSession> entry : sessions.entrySet()) {
        if (connectionId.equals(entry.getKey().connectionId)) {
          entry.getValue().close();
        }
      }
      DaemonAdmission admission =
          server.admit(
              registration(environmentIdForToken(token), token, daemonInstanceId), () -> {});
      if (!(admission instanceof DaemonAdmission.Admitted admitted)) {
        throw new IllegalStateException("admission failed: " + admission);
      }
      FakeControlChannel channel = new FakeControlChannel(connectionId);
      DaemonSession session = server.open(admitted, channel, channel.ideStream);
      sessions.put(channel, session);
      session.receive(
          readyEnvelope(environmentId, 1L, new DaemonRuntimeStatus(DAEMON_VERSION, null)));
      session.applyCapabilities(channel, enabledCapabilities());
      return channel;
    }

    FakeControlChannel reconnectReady(String connectionId) {
      leaseStore.markLeaseInactive(ENVIRONMENT_ID);
      return connectReady(connectionId);
    }

    void receive(FakeControlChannel channel, Envelope envelope) {
      DaemonSession session = sessions.get(channel);
      if (session != null) {
        session.receive(envelope);
        if (envelope.getMessageType() == MessageType.READY && session.isReady()) {
          session.applyCapabilities(channel, enabledCapabilities());
        }
      }
    }

    void receiveReady(FakeControlChannel channel) {
      receiveReady(channel, 1L, new DaemonRuntimeStatus(DAEMON_VERSION, null));
    }

    void receiveReady(FakeControlChannel channel, long revision, DaemonRuntimeStatus status) {
      receive(channel, readyEnvelope(ENVIRONMENT_ID, revision, status));
    }

    DaemonSession sessionOf(FakeControlChannel channel) {
      return sessions.get(channel);
    }

    void close(String connectionId) {
      DaemonSession session = null;
      for (Map.Entry<FakeControlChannel, DaemonSession> entry : sessions.entrySet()) {
        if (entry.getKey().connectionId().equals(connectionId)) {
          session = entry.getValue();
          break;
        }
      }
      if (session != null) {
        session.closed();
      }
    }

    void close(FakeControlChannel channel) {
      DaemonSession session = sessions.get(channel);
      if (session != null) {
        session.closed();
      }
    }
  }

  static final class FakeLeaseStore implements DaemonLeaseStore {

    int heartbeatCount;
    boolean holdsReadyLease = true;
    EnvironmentId additionalEnvironmentId;
    boolean heartbeatResult = true;
    final Map<EnvironmentId, UUID> activeLeaseTokens = new ConcurrentHashMap<>();
    Set<String> negotiatedCapabilities;
    List<DaemonCapabilityConfigurationStatus> persistedCapabilityStatuses = List.of();
    boolean acquired;
    boolean disconnected;
    boolean released;
    int releaseCalls;
    boolean databaseUnavailable;
    boolean markReadyResult = true;
    boolean rejected;
    boolean retryLater;
    DaemonReadyMetadata readyMetadata;
    final List<EnvironmentId> runtimeStatusChanges = new ArrayList<>();
    boolean runtimeStatusNotificationFails;
    boolean runtimeStatusFenceLost;

    Throwable releaseFailure;

    @Override
    public Optional<UUID> routeGeneration(EnvironmentId environmentId) {
      return Optional.of(ROUTE_GENERATION);
    }

    @Override
    public LeaseBindResult tryAcquire(
        EnvironmentId environmentId,
        String registrationToken,
        UUID daemonInstanceId,
        byte[] daemonPublicKey,
        UUID expectedGeneration,
        Duration leaseDuration) {
      if (databaseUnavailable) {
        throw new IllegalStateException("database unavailable");
      }
      if (rejected) {
        return new LeaseBindResult.Rejected("route rejected");
      }
      if (retryLater) {
        return new LeaseBindResult.RetryLater("route retry later");
      }
      if (!TOKEN.equals(registrationToken) && !OTHER_TOKEN.equals(registrationToken)) {
        return new LeaseBindResult.Rejected("invalid registration token");
      }
      if ((TOKEN.equals(registrationToken)
              && !ENVIRONMENT_ID.equals(environmentId)
              && !environmentId.equals(additionalEnvironmentId))
          || (OTHER_TOKEN.equals(registrationToken)
              && !OTHER_ENVIRONMENT_ID.equals(environmentId))) {
        return new LeaseBindResult.Rejected("registration scope mismatch");
      }
      if (!ROUTE_GENERATION.equals(expectedGeneration)) {
        return new LeaseBindResult.Rejected("stale route generation");
      }
      UUID leaseToken = UUID.randomUUID();
      if (activeLeaseTokens.putIfAbsent(environmentId, leaseToken) != null) {
        return new LeaseBindResult.RetryLater("route actively held");
      }
      acquired = true;
      return new LeaseBindResult.Acquired(leaseToken, ROUTE_GENERATION);
    }

    @Override
    public boolean markReady(
        EnvironmentId environmentId,
        UUID leaseToken,
        DaemonReadyMetadata readyMetadata,
        Duration leaseDuration) {
      if (databaseUnavailable) {
        throw new IllegalStateException("database unavailable");
      }
      this.readyMetadata = readyMetadata;
      return markReadyResult;
    }

    @Override
    public boolean heartbeat(EnvironmentId environmentId, UUID leaseToken, Duration leaseDuration) {
      heartbeatCount++;
      return heartbeatResult;
    }

    @Override
    public boolean updateNegotiatedCapabilities(
        EnvironmentId environmentId, UUID leaseToken, Set<String> enabledCapabilities) {
      if (databaseUnavailable) {
        throw new IllegalStateException("database unavailable");
      }
      if (!holdsReadyLease || !leaseToken.equals(activeLeaseTokens.get(environmentId))) {
        return false;
      }
      negotiatedCapabilities = Set.copyOf(enabledCapabilities);
      return true;
    }

    @Override
    public boolean clearNegotiatedCapabilities(EnvironmentId environmentId, UUID leaseToken) {
      if (databaseUnavailable
          || !holdsReadyLease
          || !leaseToken.equals(activeLeaseTokens.get(environmentId))) {
        return false;
      }
      negotiatedCapabilities = null;
      return true;
    }

    @Override
    public boolean updateCapabilityConfigurationProblems(
        EnvironmentId environmentId,
        UUID leaseToken,
        List<DaemonCapabilityConfigurationStatus> capabilityStatuses) {
      if (databaseUnavailable
          || !holdsReadyLease
          || !leaseToken.equals(activeLeaseTokens.get(environmentId))) {
        return false;
      }
      persistedCapabilityStatuses = List.copyOf(capabilityStatuses);
      return true;
    }

    @Override
    public boolean runtimeStatusChanged(EnvironmentId environmentId, UUID leaseToken) {
      if (runtimeStatusNotificationFails) {
        throw new IllegalStateException("runtime status notification unavailable");
      }
      if (runtimeStatusFenceLost || !holdsReadyLease) {
        return false;
      }
      runtimeStatusChanges.add(environmentId);
      return true;
    }

    @Override
    public boolean disconnect(
        EnvironmentId environmentId, UUID leaseToken, Duration graceDuration) {
      if (databaseUnavailable) {
        throw new IllegalStateException("database unavailable");
      }
      disconnected = true;
      return true;
    }

    @Override
    public boolean release(EnvironmentId environmentId, UUID leaseToken) {
      releaseCalls++;
      if (databaseUnavailable) {
        throw new IllegalStateException("database unavailable");
      }
      if (releaseFailure != null) {
        throwUnchecked(releaseFailure);
      }
      released = true;
      return activeLeaseTokens.remove(environmentId, leaseToken);
    }

    @Override
    public boolean holdsReadyLease(EnvironmentId environmentId, UUID leaseToken) {
      if (databaseUnavailable) {
        throw new IllegalStateException("database unavailable");
      }
      return holdsReadyLease;
    }

    @Override
    public boolean hasActiveLeaseToken(EnvironmentId environmentId, UUID leaseToken) {
      if (databaseUnavailable) {
        throw new IllegalStateException("database unavailable");
      }
      return leaseToken.equals(activeLeaseTokens.get(environmentId));
    }

    void markLeaseInactive(EnvironmentId environmentId) {
      activeLeaseTokens.remove(environmentId);
    }
  }

  static final class RecordingListener implements EnvironmentCapabilityExecutionListener {

    final List<EnvironmentCapabilityResult> partials = new ArrayList<>();
    EnvironmentCapabilityResult completed;
    Throwable error;
    int errorCount;
    int exitConfirmations;

    @Override
    public void onPartial(EnvironmentCapabilityResult partial) {
      partials.add(partial);
    }

    @Override
    public void onComplete(EnvironmentCapabilityResult result) {
      completed = result;
    }

    @Override
    public void onError(Throwable error) {
      this.error = error;
      errorCount++;
    }

    @Override
    public void onExitConfirmed() {
      exitConfirmations++;
    }

    String completedText() {
      return completed == null ? null : ((TextResultContent) completed.contents().get(0)).text();
    }

    String partialText(int index) {
      return ((TextResultContent) partials.get(index).contents().get(0)).text();
    }
  }

  static class SerialListener implements EnvironmentCapabilityExecutionListener {

    private final List<String> events = new CopyOnWriteArrayList<>();

    @Override
    public void onPartial(EnvironmentCapabilityResult partial) {
      events.add("partial:" + ((TextResultContent) partial.contents().get(0)).text());
    }

    @Override
    public void onComplete(EnvironmentCapabilityResult result) {
      events.add("complete:" + ((TextResultContent) result.contents().get(0)).text());
    }

    @Override
    public void onError(Throwable error) {
      events.add("error:" + error.getClass().getSimpleName());
    }

    @Override
    public void onExitConfirmed() {
      events.add("exit");
    }

    List<String> events() {
      return List.copyOf(events);
    }
  }

  static final class TestAgentTurnStreams
      implements EnvironmentIdeStream, EnvironmentAgentTurnStreams {
    @Override
    public DaemonConnectionIdentity identity() {
      return new DaemonConnectionIdentity(ENVIRONMENT_ID, INSTANCE_ID);
    }

    @Override
    public Exchange open(IdeStreamOpen request) {
      throw new UnsupportedOperationException();
    }

    @Override
    public AgentTurnSubscription openAgentTurn(AgentTurnOpen open) {
      return new TestAgentTurnSubscription(open);
    }
  }

  private static final class TestAgentTurnSubscription implements AgentTurnSubscription {
    private final AgentTurnEvent event;
    private long acknowledgedCursor;
    private boolean closed;

    private TestAgentTurnSubscription(AgentTurnOpen open) {
      event =
          AgentTurnEvent.newBuilder()
              .setTurnId(open.getTurnId())
              .setStreamEpoch(open.getStreamEpoch())
              .setCursor(open.getCommittedCursor() + 1)
              .setRuntimeEventJson("{}")
              .build();
      acknowledgedCursor = open.getCommittedCursor();
    }

    @Override
    public AgentTurnEvent readEvent() {
      if (closed) {
        throw new IllegalStateException("subscription closed");
      }
      return event;
    }

    @Override
    public void acknowledge(long committedCursor) {
      acknowledgedCursor = committedCursor;
    }

    @Override
    public long receivedCursor() {
      return event.getCursor();
    }

    @Override
    public long acknowledgedCursor() {
      return acknowledgedCursor;
    }

    @Override
    public void finish() {
      close();
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  static final class FakeControlChannel implements DaemonControlChannel {

    final EnvironmentIdeStream ideStream = new TestAgentTurnStreams();
    private final String connectionId;
    private final List<Envelope> envelopes = new CopyOnWriteArrayList<>();
    private volatile boolean open = true;
    private volatile boolean closed = false;
    private volatile int closeCount = 0;

    volatile boolean busyNextOffer;
    volatile boolean failNextOffer;
    volatile boolean holdNextOffer;
    volatile Runnable afterOffer;
    Throwable closeFailure;

    private volatile int closeAfterFlushCount = 0;
    private volatile int drainCount = 0;

    private final CountDownLatch offerEntered = new CountDownLatch(1);
    private final CountDownLatch offerReleased = new CountDownLatch(1);

    FakeControlChannel(String connectionId) {
      this.connectionId = connectionId;
    }

    public String connectionId() {
      return connectionId;
    }

    @Override
    public DaemonOfferResult offer(Envelope envelope) {
      if (holdNextOffer) {
        holdNextOffer = false;
        offerEntered.countDown();
        try {
          if (!offerReleased.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("offer hold was not released");
          }
        } catch (InterruptedException error) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException("offer hold interrupted", error);
        }
      }
      if (!open || closed) {
        return DaemonOfferResult.CLOSED;
      }
      ControlProtocolCodec.encodeFrame(envelope);
      if (busyNextOffer) {
        busyNextOffer = false;
        return DaemonOfferResult.BUSY;
      }
      if (failNextOffer) {
        failNextOffer = false;
        throw new IllegalStateException("transport send failed");
      }
      envelopes.add(envelope);
      Runnable callback = afterOffer;
      if (callback != null) {
        callback.run();
      }
      return DaemonOfferResult.ACCEPTED;
    }

    @Override
    public void drain() {
      drainCount++;
      closeAfterFlush();
    }

    int drainCount() {
      return drainCount;
    }

    @Override
    public void closeAfterFlush() {
      closeAfterFlushCount++;
      close();
    }

    int closeAfterFlushCount() {
      return closeAfterFlushCount;
    }

    @Override
    public void close() {
      open = false;
      closed = true;
      closeCount++;
      if (closeFailure != null) {
        throwUnchecked(closeFailure);
      }
    }

    List<Envelope> envelopes() {
      return envelopes;
    }

    List<MessageType> messageTypes() {
      return envelopes.stream()
          .map(Envelope::getMessageType)
          .filter(type -> type != MessageType.ENVIRONMENT_CONFIG)
          .toList();
    }

    List<MessageType> allMessageTypes() {
      return envelopes.stream().map(Envelope::getMessageType).toList();
    }

    long countOf(MessageType type) {
      return envelopes.stream().filter(envelope -> envelope.getMessageType() == type).count();
    }

    Envelope lastEnvelope() {
      return envelopes.isEmpty() ? null : envelopes.get(envelopes.size() - 1);
    }

    boolean closed() {
      return closed;
    }

    int closeCount() {
      return closeCount;
    }

    boolean awaitOfferEntered() {
      try {
        return offerEntered.await(5, TimeUnit.SECONDS);
      } catch (InterruptedException error) {
        Thread.currentThread().interrupt();
        return false;
      }
    }

    void releaseOffer() {
      offerReleased.countDown();
    }
  }

  static final class FakeTicketService implements DaemonResourceTicketService {

    final List<TransferRequest> reserves = new ArrayList<>();
    final List<UUID> commits = new ArrayList<>();
    final List<UUID> renewals = new ArrayList<>();
    long initialPresignExpiry = Long.MAX_VALUE;
    boolean refuseRenewal;
    final List<UUID> releases = new ArrayList<>();
    boolean failNextReserve;
    boolean pendingReserve;
    UUID pendingUploadId;
    RuntimeException releaseFailure;

    /** 可选：在真正执行释放前回调一次，供测试观察释放发生时的连接状态。 */
    Runnable onRelease;

    @Override
    public Ticket reserve(
        EnvironmentId environmentId, String invocationId, TransferRequest request) {
      reserves.add(request);
      if (failNextReserve) {
        failNextReserve = false;
        return new Ticket.Failed("storage is unavailable");
      }
      if (pendingReserve) {
        UUID uploadId = pendingUploadId == null ? request.transferId() : pendingUploadId;
        return new Ticket.Pending(
            uploadId,
            new DaemonPresignedPut(
                "PUT",
                "https://storage.invalid/uploads/" + uploadId,
                Map.of("If-None-Match", "*"),
                initialPresignExpiry));
      }
      return new Ticket.Ready(request.transferId());
    }

    @Override
    public Ticket renew(EnvironmentId environmentId, String invocationId, UUID uploadId) {
      renewals.add(uploadId);
      return refuseRenewal
          ? new Ticket.Failed("storage is unavailable")
          : new Ticket.Pending(
              uploadId,
              new DaemonPresignedPut(
                  "PUT",
                  "https://storage.invalid/renewed/" + uploadId,
                  Map.of("If-None-Match", "*"),
                  Long.MAX_VALUE));
    }

    @Override
    public Ticket commit(EnvironmentId environmentId, String invocationId, UUID uploadId) {
      commits.add(uploadId);
      return new Ticket.Ready(uploadId);
    }

    @Override
    public void release(EnvironmentId environmentId, String invocationId, UUID uploadId) {
      if (onRelease != null) {
        onRelease.run();
      }
      if (releaseFailure != null) {
        throw releaseFailure;
      }
      if (uploadId != null) {
        releases.add(uploadId);
      }
    }
  }

  static List<EnvironmentCapabilityDescriptor> capabilityDescriptors() {
    return List.of(
            EnvironmentCapabilityIds.FS_READ,
            EnvironmentCapabilityIds.FS_WRITE,
            EnvironmentCapabilityIds.FS_EDIT,
            EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
            EnvironmentCapabilityIds.FS_WRITE_PREVIEW,
            EnvironmentCapabilityIds.PROCESS_EXEC,
            EnvironmentCapabilityIds.FS_GREP,
            EnvironmentCapabilityIds.FS_FIND_FILES,
            EnvironmentCapabilityIds.LSP_GOTO_DEFINITION,
            EnvironmentCapabilityIds.LSP_WORKSPACE_SYMBOLS,
            EnvironmentCapabilityIds.LSP_JAVA_DECOMPILE,
            EnvironmentCapabilityIds.AGENT_CONTEXT,
            EnvironmentCapabilityIds.HOST_DIRECTORIES)
        .stream()
        .map(EnvironmentCapabilityCatalog::require)
        .toList();
  }
}
