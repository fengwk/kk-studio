package fun.fengwk.kkstudio.web.daemon;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.websocket.server.config.JettyWebSocketServletContainerInitializer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.websocket.api.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.DaemonCapabilityConfigurationStatus;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.daemon.protocol.DaemonConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileReadGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileStreamGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.ImageInputTier;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonLeaseStore;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonResourceTicketService;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentConfigSnapshot;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentConfigSource;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentServerSettings;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentSessionListener;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentUpdateListener;
import fun.fengwk.kkstudio.platform.daemon.server.ExecutionExitReceiptLookup;
import fun.fengwk.kkstudio.platform.daemon.server.LeaseBindResult;
import fun.fengwk.kkstudio.platform.orchestration.relay.RelayRouter;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.interfaces.XECPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class DaemonWebSocketEndpointTest {
  private static final EnvironmentId HINT = EnvironmentId.of(9007199254740993L);
  private static final UUID INSTANCE_ID = UUID.fromString("d81374b1-16d6-4f8a-a87e-dc50a6d96b1f");
  private static final UUID INITIAL_GENERATION =
      UUID.fromString("f74ed08e-2eeb-427d-bd78-f818af171c28");
  private static final String VALID_TOKEN = "registration-token-valid";
  private static final String INVALID_TOKEN = "registration-token-invalid";

  private Server server;
  private ServerConnector connector;
  private ScheduledExecutorService timers;
  private EnvironmentDaemonServer sessions;
  private DaemonWebSocketController controller;
  private FakeLeaseStore leaseStore;
  private String studioPublicKey;
  private UUID deploymentId;
  private Path temporaryDirectory;
  private Process peer;
  private Path peerReadyFile;
  private Path peerReleaseFile;
  private Path peerEventsFile;
  private final AtomicInteger peerStarts = new AtomicInteger();

  @BeforeEach
  void setUp() throws Exception {
    var keyPair = KeyPairGenerator.getInstance("X25519").generateKeyPair();
    StudioNoiseKeys noiseKeys = mock(StudioNoiseKeys.class);
    deploymentId = UUID.randomUUID();
    when(noiseKeys.deploymentId()).thenReturn(deploymentId);
    when(noiseKeys.privateKey()).thenReturn(keyPair.getPrivate());
    studioPublicKey = Base64.getEncoder().encodeToString(rawX25519PublicKey(keyPair.getPublic()));

    leaseStore = new FakeLeaseStore(INITIAL_GENERATION, VALID_TOKEN);
    EnvironmentConfigSource configSource =
        ignored ->
            Optional.of(
                new EnvironmentConfigSnapshot(
                    1, DaemonConfiguration.getDefaultInstance(), Map.of()));
    EnvironmentSessionListener sessionListener = ignored -> leaseStore.ready.countDown();
    EnvironmentUpdateListener updateListener = (environmentId, result) -> {};
    DaemonResourceTicketService ticketService = mock(DaemonResourceTicketService.class);
    EnvironmentServerSettings settings =
        new EnvironmentServerSettings(Duration.ofSeconds(30), 1024, ImageInputTier.P720);
    Executor configExecutor = Runnable::run;
    ExecutionExitReceiptLookup receiptLookup = (environmentId, remoteExecutionId) -> false;
    var json = new JsonMapper();
    sessions =
        new EnvironmentDaemonServer(
            leaseStore,
            configSource,
            sessionListener,
            updateListener,
            ticketService,
            () -> settings,
            configExecutor,
            receiptLookup,
            Clock.systemUTC(),
            (environmentId, call) -> {
              assertEquals(HINT, environmentId);
              assertEquals(9007199254740993L, call.getExecution().getExecutionId());
              assertEquals(9007199254740994L, call.getExecution().getControlId());
              assertEquals("/workspace", call.getExecution().getCwd());
              return ExecutionResult.newBuilder()
                  .setResultJson(
                      json.writeValueAsString(
                          Map.of("operation", call.getOperation(), "args", call.getArgsList())))
                  .build();
            },
            (execution, control, environment) -> false);

    timers = Executors.newSingleThreadScheduledExecutor();
    controller =
        new DaemonWebSocketController(
            noiseKeys, sessions, timers, new RelayConnections(), mock(RelayRouter.class));
    server = new Server();
    connector = new ServerConnector(server);
    connector.setHost("127.0.0.1");
    connector.setPort(0);
    server.addConnector(connector);
    ServletContextHandler context = new ServletContextHandler("/");
    JettyWebSocketServletContainerInitializer.configure(context, null);
    context.addServlet(
        new HttpServlet() {
          @Override
          protected void doGet(HttpServletRequest request, HttpServletResponse response)
              throws IOException {
            controller.handle(request, response);
          }
        },
        DaemonWebSocketController.PATH);
    server.setHandler(context);
    server.start();
    temporaryDirectory = Files.createTempDirectory("daemon-endpoint-interop-");
  }

  @AfterEach
  void tearDown() throws Exception {
    if (sessions != null) {
      sessions.environmentDeleted(HINT);
    }
    if (peerReleaseFile != null) {
      Files.createDirectories(peerReleaseFile.getParent());
      Files.writeString(peerReleaseFile, "release");
    }
    if (peer != null) {
      if (!peer.waitFor(5, TimeUnit.SECONDS)) {
        peer.destroyForcibly();
        peer.waitFor(5, TimeUnit.SECONDS);
      }
    }
    if (server != null) {
      server.stop();
    }
    if (timers != null) {
      timers.shutdownNow();
    }
    if (temporaryDirectory != null) {
      try (var paths = Files.walk(temporaryDirectory)) {
        paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
  }

  @Test
  void rejectsMissingOrNonCanonicalRouteHintBeforeUpgrade() throws Exception {
    assertEquals(400, responseFor().getStatus());
    assertEquals(400, responseFor("0" + HINT).getStatus());
    assertEquals(400, responseFor(HINT.toString(), HINT.toString()).getStatus());
  }

  // 意图：验证 /ws/daemon 建连时关闭 Jetty 默认 30s 空闲超时，由 DaemonMuxSession 的心跳与读超时统一负责保活。
  @Test
  void daemonSocketDisablesJettyIdleTimeoutOnOpen() {
    var noiseKeys = mock(StudioNoiseKeys.class);
    var socket =
        new DaemonWebSocketController.DaemonSocket(
            HINT, noiseKeys, sessions, timers, new RelayConnections(), mock(RelayRouter.class));
    var jettySession = mock(Session.class);
    socket.onWebSocketOpen(jettySession);
    verify(jettySession).setIdleTimeout(Duration.ZERO);
    socket.close();
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "IDE_MUX_TEST_PEER", matches = ".+")
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void goDialRegistersThroughProductionWebSocketAndDisconnects() throws Exception {
    startPeer("hold", VALID_TOKEN);
    awaitPeerReady();
    assertTrue(leaseStore.acquired.await(5, TimeUnit.SECONDS), "real admission was not acquired");

    Files.writeString(peerReleaseFile, "release");
    awaitPeerExit();
    assertTrue(
        leaseStore.released.await(5, TimeUnit.SECONDS), "active disconnect did not release lease");
    assertEquals(1, leaseStore.releaseCount.get());
    assertEquals(1, leaseStore.admissionAttempts.get());
    assertEquals(INITIAL_GENERATION, leaseStore.expectedGeneration.get());

    startPeer("reconnect", VALID_TOKEN);
    awaitPeerReady();
    assertEquals(2, leaseStore.acquisitions.get());
    Files.writeString(peerReleaseFile, "release");
    awaitPeerExit();
    awaitLeaseReleaseCount(2);
    assertEquals(2, leaseStore.admissionAttempts.get());
  }

  @ParameterizedTest
  @ValueSource(strings = {"execution-studio", "execution-env"})
  @EnabledIfEnvironmentVariable(named = "IDE_MUX_TEST_PEER", matches = ".+")
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void goExecutionCallsReachJavaHandlersOverNegotiatedCapabilities(String mode) throws Exception {
    startPeer(mode, VALID_TOKEN);
    awaitPeerExit();
    assertEquals(1, leaseStore.acquisitions.get());
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "IDE_MUX_TEST_PEER", matches = ".+")
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void retainedStudioGrantIsReplayedAfterSameInstanceReconnectAndCapabilitiesApplied()
      throws Exception {
    Grant grant = newStudioFileGrant();
    var owner = new DaemonGrantRegistry.Owner(nextId(), UUID.randomUUID(), UUID.randomUUID());

    startPeer("grant-replay", VALID_TOKEN);
    awaitPeerReady();
    assertTrue(leaseStore.acquired.await(5, TimeUnit.SECONDS), "real admission was not acquired");
    var admitted = sessions.grantRegistry().upsert(HINT, INSTANCE_ID.toString(), owner, grant);
    admitted.toCompletableFuture().get(5, TimeUnit.SECONDS);
    awaitPeerEvent("GRANT");

    Files.writeString(peerReleaseFile, "release");
    awaitPeerExit();
    awaitLeaseReleaseCount(1);

    startPeer("grant-replay", VALID_TOKEN);
    awaitPeerReady();
    awaitPeerEvent("GRANT");
    Files.writeString(peerReleaseFile, "release");
    awaitPeerExit();
    awaitLeaseReleaseCount(2);
    assertEquals(2, leaseStore.acquisitions.get());
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "IDE_MUX_TEST_PEER", matches = ".+")
  @Timeout(value = 90, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void productionGrantRenewalAdvancesGoObservedExpiry() throws Exception {
    Grant grant = newStudioFileGrant();
    var owner = new DaemonGrantRegistry.Owner(nextId(), UUID.randomUUID(), UUID.randomUUID());

    startPeer("grant-renewal", VALID_TOKEN);
    awaitPeerReady();
    assertTrue(leaseStore.acquired.await(5, TimeUnit.SECONDS), "real admission was not acquired");
    var admitted = sessions.grantRegistry().upsert(HINT, INSTANCE_ID.toString(), owner, grant);
    admitted.toCompletableFuture().get(5, TimeUnit.SECONDS);
    awaitPeerEvent("GRANT");
    awaitPeerEvent("RENEWED", Duration.ofSeconds(75));

    Files.writeString(peerReleaseFile, "release");
    awaitPeerExit();
    awaitLeaseReleaseCount(1);
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "IDE_MUX_TEST_PEER", matches = ".+")
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void goDialReportsWrongRegistrationTokenAsRejected() throws Exception {
    startPeer("reject", INVALID_TOKEN);
    awaitPeerReady();
    awaitPeerExit();

    assertEquals(1, leaseStore.admissionAttempts.get());
    assertEquals(0, leaseStore.acquisitions.get());
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "IDE_MUX_TEST_PEER", matches = ".+")
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void goDialRejectsRouteGenerationChangedAfterSnapshot() throws Exception {
    leaseStore.pauseNextRouteSnapshot();
    startPeer("reject", VALID_TOKEN);
    assertTrue(leaseStore.routeSnapshotTaken.await(5, TimeUnit.SECONDS));
    UUID currentGeneration = UUID.randomUUID();
    leaseStore.generation.set(currentGeneration);
    leaseStore.resumeRouteSnapshot.countDown();

    awaitPeerReady();
    awaitPeerExit();
    assertEquals(INITIAL_GENERATION, leaseStore.expectedGeneration.get());
    assertEquals(1, leaseStore.admissionAttempts.get());
    assertEquals(0, leaseStore.acquisitions.get());
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "IDE_MUX_TEST_PEER", matches = ".+")
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void goNoisePeerRejectsOpenBeforeAuthWithoutAttemptingAdmission() throws Exception {
    startPeer("preauth-open", VALID_TOKEN);
    awaitPeerReady();
    awaitPeerExit();

    assertEquals(0, leaseStore.admissionAttempts.get());
    assertEquals(0, leaseStore.acquisitions.get());
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "IDE_MUX_TEST_PEER", matches = ".+")
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void archiveClosesAnAdmittedGoConnectionAndRejectsRegistrationRetry() throws Exception {
    startPeer("hold", VALID_TOKEN);
    awaitPeerReady();
    assertTrue(leaseStore.acquired.await(5, TimeUnit.SECONDS));

    assertTrue(leaseStore.ready.await(5, TimeUnit.SECONDS), "Daemon never sent READY");
    assertTrue(sessions.connectionIdentity(HINT).isPresent());
    leaseStore.archive();
    sessions.environmentDeleted(HINT);
    awaitPeerExit();
    assertTrue(leaseStore.released.await(5, TimeUnit.SECONDS));

    startPeer("reject", VALID_TOKEN);
    awaitPeerReady();
    awaitPeerExit();
    assertEquals(2, leaseStore.admissionAttempts.get());
    assertEquals(1, leaseStore.acquisitions.get());
  }

  private Grant newStudioFileGrant() throws Exception {
    var subjectKeyPair = KeyPairGenerator.getInstance("X25519").generateKeyPair();
    var subjectKey = ByteString.copyFrom(rawX25519PublicKey(subjectKeyPair.getPublic()));
    return Grant.newBuilder()
        .setKey(
            GrantKey.newBuilder()
                .setSubjectKey(subjectKey)
                .setStreamType("file")
                .setReference("5cbf38c5-6a86-4ba3-9d3f-1234567890ab"))
        .setParams(
            FileStreamGrant.newBuilder()
                .setRead(FileReadGrant.newBuilder().setManagedEntryId(UUID.randomUUID().toString()))
                .build()
                .toByteString())
        .build();
  }

  private static byte[] rawX25519PublicKey(PublicKey publicKey) {
    byte[] bigEndian = ((XECPublicKey) publicKey).getU().toByteArray();
    byte[] littleEndian = new byte[32];
    for (int i = 0; i < littleEndian.length && i < bigEndian.length; i++) {
      littleEndian[i] = bigEndian[bigEndian.length - 1 - i];
    }
    return littleEndian;
  }

  private void startPeer(String mode, String token) throws IOException {
    Path directory =
        Files.createDirectory(
            temporaryDirectory.resolve("peer-" + mode + "-" + peerStarts.incrementAndGet()));
    peerReadyFile = directory.resolve("ready");
    peerReleaseFile = directory.resolve("release");
    peerEventsFile = directory.resolve("events");
    ProcessBuilder builder =
        new ProcessBuilder(
            System.getenv("IDE_MUX_TEST_PEER"), "-test.run=^TestDaemonRegistrationInteropPeer$");
    builder.environment().put("DAEMON_REGISTRATION_TEST_MODE", mode);
    builder.environment().put("DAEMON_REGISTRATION_STUDIO_URL", studioOrigin());
    builder.environment().put("DAEMON_REGISTRATION_ENVIRONMENT_ID", HINT.toString());
    builder.environment().put("DAEMON_REGISTRATION_DEPLOYMENT_ID", deploymentId.toString());
    builder.environment().put("DAEMON_REGISTRATION_INSTANCE_ID", INSTANCE_ID.toString());
    builder.environment().put("DAEMON_REGISTRATION_TOKEN", token);
    builder.environment().put("DAEMON_REGISTRATION_STUDIO_KEY", studioPublicKey);
    builder.environment().put("DAEMON_REGISTRATION_READY_FILE", peerReadyFile.toString());
    builder.environment().put("DAEMON_REGISTRATION_RELEASE_FILE", peerReleaseFile.toString());
    builder.environment().put("DAEMON_REGISTRATION_EVENTS_FILE", peerEventsFile.toString());
    peer = builder.start();
  }

  private void awaitPeerReady() throws InterruptedException, IOException {
    awaitFile(peerReadyFile);
  }

  private void awaitPeerEvent(String expected) throws IOException, InterruptedException {
    awaitPeerEvent(expected, Duration.ofSeconds(5));
  }

  private void awaitPeerEvent(String expected, Duration timeout)
      throws IOException, InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      if (Files.exists(peerEventsFile)
          && Files.readAllLines(peerEventsFile).stream().anyMatch(expected::equals)) {
        return;
      }
      if (!peer.isAlive()) {
        String output = new String(peer.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        throw new AssertionError(
            "Go registration peer exited before event " + expected + ": " + output);
      }
      Thread.sleep(20);
    }
    throw new AssertionError("Go registration peer did not report event " + expected);
  }

  private void awaitLeaseReleaseCount(int expected) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (leaseStore.releaseCount.get() < expected && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertEquals(expected, leaseStore.releaseCount.get());
  }

  private void awaitPeerExit() throws Exception {
    assertTrue(peer.waitFor(10, TimeUnit.SECONDS), "Go registration peer did not exit");
    String output = new String(peer.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, peer.exitValue(), output);
  }

  private void awaitFile(Path readyFile) throws IOException, InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!Files.exists(readyFile)) {
      if (!peer.isAlive()) {
        String output = new String(peer.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        throw new AssertionError("Go registration peer exited before readiness: " + output);
      }
      if (System.nanoTime() >= deadline) {
        throw new AssertionError("Go registration peer did not create its readiness marker");
      }
      Thread.sleep(20);
    }
  }

  private String studioOrigin() {
    return "http://127.0.0.1:" + connector.getLocalPort();
  }

  private MockHttpServletResponse responseFor(String... environmentIds) throws IOException {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setMethod("GET");
    request.addHeader("Upgrade", "websocket");
    request.addHeader("Connection", "Upgrade");
    for (String environmentId : environmentIds) {
      request.addParameter("environmentId", environmentId);
    }
    MockHttpServletResponse response = new MockHttpServletResponse();
    controller.handle(request, response);
    return response;
  }

  private static final class FakeLeaseStore implements DaemonLeaseStore {
    private final String validToken;
    private final AtomicReference<UUID> generation;
    private final AtomicReference<UUID> activeLeaseToken = new AtomicReference<>();
    private final AtomicReference<UUID> expectedGeneration = new AtomicReference<>();
    private final AtomicInteger admissionAttempts = new AtomicInteger();
    private final AtomicInteger acquisitions = new AtomicInteger();
    private final AtomicInteger releaseCount = new AtomicInteger();
    private final CountDownLatch acquired = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private volatile CountDownLatch routeSnapshotTaken = new CountDownLatch(0);
    private volatile CountDownLatch resumeRouteSnapshot = new CountDownLatch(0);
    private volatile boolean archived;
    private final CountDownLatch ready = new CountDownLatch(1);

    private FakeLeaseStore(UUID generation, String validToken) {
      this.generation = new AtomicReference<>(generation);
      this.validToken = validToken;
    }

    private void pauseNextRouteSnapshot() {
      routeSnapshotTaken = new CountDownLatch(1);
      resumeRouteSnapshot = new CountDownLatch(1);
    }

    private void archive() {
      archived = true;
      generation.set(null);
    }

    @Override
    public Optional<UUID> routeGeneration(EnvironmentId environmentId) {
      UUID snapshot = generation.get();
      routeSnapshotTaken.countDown();
      try {
        if (!resumeRouteSnapshot.await(5, TimeUnit.SECONDS)) {
          throw new IllegalStateException("timed out waiting to release route snapshot");
        }
      } catch (InterruptedException error) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted waiting to release route snapshot", error);
      }
      return Optional.ofNullable(snapshot);
    }

    @Override
    public LeaseBindResult tryAcquire(
        EnvironmentId environmentId,
        String registrationToken,
        UUID daemonInstanceId,
        byte[] daemonPublicKey,
        UUID expectedGeneration,
        Duration leaseDuration) {
      admissionAttempts.incrementAndGet();
      this.expectedGeneration.set(expectedGeneration);
      if (archived
          || !validToken.equals(registrationToken)
          || !generation.get().equals(expectedGeneration)) {
        return new LeaseBindResult.Rejected();
      }
      UUID leaseToken = UUID.randomUUID();
      activeLeaseToken.set(leaseToken);
      acquisitions.incrementAndGet();
      acquired.countDown();
      return new LeaseBindResult.Acquired(leaseToken, generation.get());
    }

    @Override
    public boolean markReady(
        EnvironmentId environmentId,
        UUID leaseToken,
        DaemonReadyMetadata readyMetadata,
        Duration leaseDuration) {
      return activeLeaseToken.get().equals(leaseToken);
    }

    @Override
    public boolean heartbeat(EnvironmentId environmentId, UUID leaseToken, Duration leaseDuration) {
      return activeLeaseToken.get().equals(leaseToken);
    }

    @Override
    public boolean runtimeStatusChanged(EnvironmentId environmentId, UUID leaseToken) {
      return activeLeaseToken.get().equals(leaseToken);
    }

    @Override
    public boolean updateNegotiatedCapabilities(
        EnvironmentId environmentId, UUID leaseToken, Set<String> enabledCapabilities) {
      return activeLeaseToken.get().equals(leaseToken);
    }

    @Override
    public boolean clearNegotiatedCapabilities(EnvironmentId environmentId, UUID leaseToken) {
      return leaseToken.equals(activeLeaseToken.get());
    }

    @Override
    public boolean updateCapabilityConfigurationProblems(
        EnvironmentId environmentId,
        UUID leaseToken,
        List<DaemonCapabilityConfigurationStatus> capabilityStatuses) {
      return runtimeStatusChanged(environmentId, leaseToken);
    }

    @Override
    public boolean release(EnvironmentId environmentId, UUID leaseToken) {
      if (activeLeaseToken.compareAndSet(leaseToken, null)) {
        releaseCount.incrementAndGet();
        released.countDown();
      }
      return true;
    }

    @Override
    public boolean holdsReadyLease(EnvironmentId environmentId, UUID leaseToken) {
      return leaseToken.equals(activeLeaseToken.get());
    }

    @Override
    public boolean hasActiveLeaseToken(EnvironmentId environmentId, UUID leaseToken) {
      return leaseToken.equals(activeLeaseToken.get());
    }
  }
}
