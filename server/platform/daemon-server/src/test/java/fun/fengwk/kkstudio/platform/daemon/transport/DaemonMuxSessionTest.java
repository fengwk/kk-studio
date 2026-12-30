package fun.fengwk.kkstudio.platform.daemon.transport;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFrameReader.readControlFrame;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxMessages;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.protocol.Architecture;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilityCatalog;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilityDescriptor;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilityHandshake;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilitySelectionApplied;
import fun.fengwk.kkstudio.platform.daemon.protocol.ConfigurationStatus;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlFraming;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolException;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.HostInfo;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.protocol.OperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.protocol.P2pSignal;
import fun.fengwk.kkstudio.platform.daemon.protocol.Ready;
import fun.fengwk.kkstudio.platform.daemon.protocol.Register;
import fun.fengwk.kkstudio.platform.daemon.protocol.RegisterAck;
import fun.fengwk.kkstudio.platform.daemon.protocol.RuntimeBody;
import fun.fengwk.kkstudio.platform.daemon.protocol.RuntimeSnapshot;
import fun.fengwk.kkstudio.platform.daemon.protocol.TempPublication;
import fun.fengwk.kkstudio.platform.daemon.protocol.UpdatePhase;
import fun.fengwk.kkstudio.platform.daemon.protocol.UpdateResult;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonAdmission;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonControlChannel;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonRegistration;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonSession;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonSessions;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Runs the Studio transport entry point against an in-process Noise/Mux daemon peer. */
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class DaemonMuxSessionTest {
  private static final EnvironmentId ENV = new EnvironmentId(9132L);
  private static final UUID INSTANCE = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");
  private static final UUID GENERATION = UUID.randomUUID();
  private static final Long RECEIPT = 9007199254740997L;
  private static final UUID DEPLOYMENT = new UUID(0, 8);
  private static final byte[] EMPTY = new byte[0];

  // A short bulk read must not turn the remaining header bytes into scalar Mux reads.
  @Test
  void readsFragmentedControlHeaderUsingBulkMuxReads() throws Exception {
    try (var pair = MuxTestPair.open()) {
      MuxStream outgoing = pair.client().open("control", 0, EMPTY);
      MuxStream incoming = pair.peer().accept();
      incoming.acknowledge(EMPTY);
      assertArrayEquals(EMPTY, outgoing.awaitAcknowledgment());

      Envelope expected = ready();
      outgoing.output().write(ControlProtocolCodec.encodeFrame(expected));
      var input = new FragmentingMuxInput(incoming.input());

      assertEquals(expected, readControlFrame(input));
      assertEquals(0, input.scalarReads);
      assertEquals(4, input.firstRequest);
      assertEquals(2, input.secondRequest);
    }
  }

  @Test
  void ideMatchesOnlyTheExactCodeServerBuildFromTheManifest() throws IOException {
    var manifest =
        new ByteArrayInputStream(
            "{\"codeServerVersion\":\"4.0-kk.test\"}".getBytes(StandardCharsets.UTF_8));
    String expected = ManagedRuntimeManifest.readCodeServerBuild(manifest);
    int ideVersion = version("ide");
    assertTrue(DaemonMuxCapabilities.matches(ideVersion, "ide", "4.0-kk.test", expected));
    assertFalse(DaemonMuxCapabilities.matches(ideVersion, "ide", "4.0-kk.other", expected));
    assertFalse(DaemonMuxCapabilities.matches(ideVersion, "ide", "4.0-kk.test", null));
    assertFalse(DaemonMuxCapabilities.matches(ideVersion + 1, "ide", "4.0-kk.test", expected));
  }

  @Test
  void registeredSessionRoutesControlAndRelayThenDrainsOnFin() throws Exception {
    // Registration binds the Noise key and route generation, and READY gates relay traffic.
    var sessions = new Sessions();
    try (var connection = new Connection(registration().build().toByteArray(), sessions)) {
      var ack = RegisterAck.parseFrom(connection.peer.awaitReady());
      assertEquals(GENERATION.toString(), ack.getRouteGeneration());
      assertEquals(DEPLOYMENT.toString(), ack.getDeploymentId());
      assertRefused(connection.peer.open("control", 1, new byte[] {1}), "control stream required");
      MuxStream control = connection.openControl();
      assertRefused(connection.peer.open("relay", 1, EMPTY), "stream unavailable");

      var ready = ready();
      control.output().write(ControlProtocolCodec.encodeFrame(ready));
      assertEquals(ready, await(sessions.received));
      var capabilities = connection.peer.accept();
      acknowledgeCapabilities(capabilities);
      assertEquals(
          List.of("file", "fs.read", "mcp"),
          select(
              capabilities,
              catalog(
                  descriptor("file", version("file")),
                  descriptor("fs.read", version("fs.read")),
                  descriptor("exec", version("exec") + 1),
                  descriptor("mcp", version("mcp")),
                  descriptor("unknown", 1),
                  descriptor("ide", version("ide")).toBuilder().setRuntimeBuild("other").build())));
      assertFalse(sessions.applied.isDone());
      assertRefused(connection.peer.open("relay", 1, EMPTY), "stream unavailable");
      apply(capabilities);
      assertEquals(Set.of("file", "fs.read", "mcp"), await(sessions.applied));
      assertEquals(INSTANCE.toString(), await(sessions.ide).identity().daemonInstanceId());
      assertArrayEquals(connection.peerKey, sessions.registration.peerStatic());
      assertEquals(GENERATION, sessions.registration.expectedGeneration());
      var identity =
          new Daemon(
              ENV.value(), INSTANCE, GENERATION, RelayTypes.encodePublicKey(connection.peerKey));
      MuxStream relay = connection.peer.open("relay", 1, new byte[] {7});
      assertEquals(identity, await(connection.relay));
      assertArrayEquals(new byte[] {7}, await(connection.relayStream).parameters());
      assertArrayEquals(EMPTY, relay.awaitAcknowledgment());
      relay.close();

      var accepted = publication();
      var declined = publication();
      connection.receiptedReport = accepted.getTempPublication();
      for (Envelope report : new Envelope[] {accepted, declined}) {
        capabilities.output().write(ControlProtocolCodec.encodeFrame(report));
        var response = readControlFrame(capabilities.input());
        assertEquals(MessageType.TEMP_PUBLICATION_RESULT, response.getMessageType());
        assertEquals(ENV.value(), response.getEnvironmentId());
        var result = response.getTempPublicationResult();
        assertEquals(report.getTempPublication().getRequestId(), result.getRequestId());
        boolean issued = accepted.getTempPublication().getRequestId().equals(result.getRequestId());
        assertEquals(issued, result.hasReceiptId());
        assertEquals(issued ? RECEIPT : 0L, result.getReceiptId());
        assertEquals(issued, result.hasReceiptId());
        assertEquals(issued ? RECEIPT : 0L, result.getReceiptId());
      }
      var signal =
          P2pSignal.newBuilder()
              .setSignalId(UUID.randomUUID().toString())
              .setEnvironmentId(ENV.value())
              .setDaemonInstanceId(INSTANCE.toString())
              .setOffer("offer")
              .build();
      control
          .output()
          .write(
              ControlProtocolCodec.encodeFrame(
                  envelope(MessageType.P2P_SIGNAL).setP2PSignal(signal).build()));
      assertEquals(signal, await(connection.signal));
      assertTrue(connection.relays.signal(identity, signal));
      assertEquals(signal, readControlFrame(control.input()).getP2PSignal());

      control.output().close();
      assertEquals(-1, control.input().read());
      await(connection.finished);
      assertTrue(sessions.closed);
      assertSame(sessions.admitted, sessions.abandoned);
      assertFalse(connection.relays.isReady(identity));
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"version", "other-version", "scope", "uuid", "protobuf", "admission", "retry"})
  void rejectsRegistrationWithoutOpeningAControlSession(String reason) throws Exception {
    // Malformed/mismatched registration must not reach admission; explicit denial also has no ACK.
    var sessions = new Sessions();
    var register = registration();
    byte[] auth =
        switch (reason) {
          case "version" -> register.setProtocolVersion(0).build().toByteArray();
            // A Daemon with a different protocol version must fail before acquiring a lease.
          case "other-version" -> register
              .setProtocolVersion(ControlProtocolCodec.PROTOCOL_VERSION + 1)
              .build()
              .toByteArray();
          case "scope" -> register.setEnvironmentId(9131L).build().toByteArray();
          case "uuid" -> register
              .setDaemonInstanceId(INSTANCE.toString().toUpperCase(Locale.ROOT))
              .build()
              .toByteArray();
          case "protobuf" -> new byte[] {(byte) 0xff};
          default -> register.build().toByteArray();
        };
    sessions.reject = reason.equals("admission");
    sessions.retry = reason.equals("retry");
    try (var connection = new Connection(auth, sessions)) {
      assertEquals(
          sessions.retry ? MuxException.UNAVAILABLE : MuxException.UNAUTHORIZED,
          assertThrows(MuxException.class, connection.peer::awaitReady).code());
      await(connection.finished);
      assertEquals(sessions.reject || sessions.retry ? 1 : 0, sessions.admissionAttempts);
      assertNull(sessions.abandoned);
      assertFalse(sessions.ide.isDone());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void refusesApplicationMessagesThatAreNotBoundToTheReadyRoute(boolean sendTemp) throws Exception {
    // A non-READY route cannot register Temp; even a READY route cannot relay for another
    // environment.
    var sessions = new Sessions();
    try (var connection = new Connection(registration().build().toByteArray(), sessions)) {
      connection.peer.awaitReady();
      var control = connection.openControl();
      Envelope message;
      if (sendTemp) {
        message = publication();
      } else {
        control.output().write(ControlProtocolCodec.encodeFrame(ready()));
        await(sessions.received);
        message =
            envelope(MessageType.P2P_SIGNAL)
                .setEnvironmentId(9131L)
                .setP2PSignal(
                    P2pSignal.newBuilder()
                        .setSignalId(UUID.randomUUID().toString())
                        .setOffer("offer")
                        .setEnvironmentId(ENV.value())
                        .setDaemonInstanceId(INSTANCE.toString()))
                .build();
      }
      control.output().write(ControlProtocolCodec.encodeFrame(message));
      var failure = assertThrows(ExecutionException.class, () -> await(connection.finished));
      assertEquals(
          sendTemp
              ? "Business envelope on control stream"
              : "P2P signal requires the bound READY route",
          assertInstanceOf(ControlProtocolException.class, failure.getCause()).getMessage());
      assertFalse(connection.signal.isDone());
      assertTrue(sessions.closed);
    }
  }

  @Test
  void releasesAdmissionWhenControlSessionCannotOpen() throws Exception {
    // Failure after control ACK must close the carrier and release the accepted admission.
    var sessions = new Sessions();
    sessions.openFailure = new IllegalStateException("admission revoked before control binding");
    try (var connection = new Connection(registration().build().toByteArray(), sessions)) {
      connection.peer.awaitReady();
      connection.peer.open("control", 1, EMPTY);
      var failure = assertThrows(ExecutionException.class, () -> await(connection.finished));
      assertSame(sessions.openFailure, failure.getCause());
      assertSame(sessions.admitted, sessions.abandoned);
      assertThrows(IOException.class, connection.peer::accept);
    }
  }

  @Test
  void revokingAdmissionInterruptsAnActiveIdeExchange() throws Exception {
    // The revocation callback handed to the core must terminate existing data streams as well as
    // control.
    var sessions = new Sessions();
    try (var connection = new Connection(registration().build().toByteArray(), sessions)) {
      connection.peer.awaitReady();
      var control = connection.openControl();
      var ready = ready();
      control.output().write(ControlProtocolCodec.encodeFrame(ready));
      assertEquals(ready, await(sessions.received));
      assertThrows(
          IOException.class, () -> await(sessions.ide).open(IdeStreamOpen.getDefaultInstance()));
      // Inject the already validated IDE selection into this transport-only fixture.
      sessions.enabled = Set.of("ide");
      MuxStream relay = connection.peer.open("relay", 1, EMPTY);
      assertArrayEquals(EMPTY, relay.awaitAcknowledgment());
      relay.close();
      try (var exchange = await(sessions.ide).open(IdeStreamOpen.getDefaultInstance())) {
        assertEquals("capabilities", connection.peer.accept().name());
        var peerStream = connection.peer.accept();
        assertEquals("ide-http", peerStream.name());
        peerStream.acknowledge(EMPTY);
        var pending = exchange.read().toCompletableFuture();
        sessions.revoke.run();
        assertInstanceOf(
            IOException.class,
            assertThrows(ExecutionException.class, () -> await(pending)).getCause());
        assertThrows(IOException.class, () -> peerStream.input().read());
        assertInstanceOf(
            IOException.class,
            assertThrows(ExecutionException.class, () -> await(connection.finished)).getCause());
        assertTrue(sessions.closed);
        assertSame(sessions.admitted, sessions.abandoned);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "absent",
        "duplicate",
        "blank",
        "zero",
        "bad-ack",
        "empty",
        "not-applied",
        "wrong-family"
      })
  void failureOrEmptySelectionDoesNotPreventManagementOrDialAgain(String mode) throws Exception {
    var sessions = new Sessions();
    try (var connection = new Connection(registration().build().toByteArray(), sessions)) {
      connection.peer.awaitReady();
      var control = connection.openControl();
      control.output().write(ControlProtocolCodec.encodeFrame(ready()));
      var capabilities = connection.peer.accept();
      assertEquals("capabilities", capabilities.name());
      if (mode.equals("absent")) {
        capabilities.reset(MuxException.REFUSED_STREAM, "unsupported");
      } else if (mode.equals("bad-ack")) {
        capabilities.acknowledge(new byte[] {1});
        assertThrows(IOException.class, () -> capabilities.input().read());
      } else {
        acknowledgeCapabilities(capabilities);
        switch (mode) {
          case "duplicate", "blank", "zero" -> {
            var invalid =
                switch (mode) {
                  case "duplicate" -> catalog(
                      descriptor("file", version("file")), descriptor("file", version("file")));
                  case "blank" -> catalog(descriptor("", 1));
                  default -> catalog(descriptor("file", 0));
                };
            write(capabilities, invalid);
            assertThrows(IOException.class, () -> capabilities.input().read());
          }
          case "empty" -> {
            assertEquals(List.of(), select(capabilities, catalog()));
            apply(capabilities);
            assertEquals(Set.of(), await(sessions.applied));
          }
          case "not-applied" -> {
            assertEquals(
                List.of("file"),
                select(capabilities, catalog(descriptor("file", version("file")))));
            write(capabilities, catalog());
            assertThrows(IOException.class, () -> capabilities.input().read());
          }
          case "wrong-family" -> {
            assertEquals(
                List.of("file"),
                select(capabilities, catalog(descriptor("file", version("file")))));
            apply(capabilities);
            await(sessions.applied);
            capabilities.output().write(ControlProtocolCodec.encodeFrame(correlatedError()));
            assertThrows(IOException.class, () -> capabilities.input().read());
          }
          default -> throw new AssertionError(mode);
        }
      }
      assertRefused(connection.peer.open("relay", 1, EMPTY), "stream unavailable");
      var update =
          envelope(MessageType.UPDATE_RESULT)
              .setUpdateResult(
                  UpdateResult.newBuilder()
                      .setOperationId(UUID.randomUUID().toString())
                      .setPhase(UpdatePhase.UPDATE_ACCEPTED))
              .build();
      control.output().write(ControlProtocolCodec.encodeFrame(correlatedError()));
      control.output().write(ControlProtocolCodec.encodeFrame(update));
      assertEquals(update, await(sessions.update));
      // A second OPEN, if queued after failure, would be returned rather than EOF.
      control.output().close();
      assertEquals(-1, control.input().read());
      assertThrows(IOException.class, connection.peer::accept);
      await(connection.finished);
      assertEquals(1, sessions.admissionAttempts);
    }
  }

  private static Envelope correlatedError() {
    var envelope = envelope(MessageType.ERROR).setInvocationId(UUID.randomUUID().toString());
    envelope.getErrorBuilder().setMessage("capability unavailable");
    return envelope.build();
  }

  private static void acknowledgeCapabilities(MuxStream stream) throws IOException {
    assertEquals("capabilities", stream.name());
    assertArrayEquals(EMPTY, stream.parameters());
    stream.acknowledge(EMPTY);
  }

  /** 随构建打包的能力版本清单；能力升级时测试跟随，不写死版本号。 */
  private static int version(String name) throws IOException {
    try (var manifest =
        DaemonMuxCapabilities.class.getResourceAsStream("/capability-versions.json")) {
      return JsonMapper.shared().readTree(manifest).path(name).path("version").asInt();
    }
  }

  private static CapabilityDescriptor descriptor(String name, int version) {
    return CapabilityDescriptor.newBuilder().setName(name).setVersion(version).build();
  }

  private static CapabilityHandshake catalog(CapabilityDescriptor... entries) {
    return CapabilityHandshake.newBuilder()
        .setCatalog(CapabilityCatalog.newBuilder().addAllEntries(List.of(entries)))
        .build();
  }

  private static List<String> select(MuxStream stream, CapabilityHandshake catalog)
      throws IOException {
    write(stream, catalog);
    var selection =
        CapabilityHandshake.parseFrom(
            MuxMessages.read(stream.input(), ControlFraming.MAX_MESSAGE_BYTES));
    assertTrue(selection.hasSelection());
    return selection.getSelection().getEnabledList();
  }

  private static void apply(MuxStream stream) throws IOException {
    write(
        stream,
        CapabilityHandshake.newBuilder()
            .setApplied(CapabilitySelectionApplied.getDefaultInstance())
            .build());
  }

  private static void write(MuxStream stream, CapabilityHandshake handshake) throws IOException {
    MuxMessages.write(stream.output(), handshake.toByteArray(), ControlFraming.MAX_MESSAGE_BYTES);
  }

  private static void assertRefused(MuxStream stream, String reason) {
    var failure = assertThrows(MuxException.class, stream::awaitAcknowledgment);
    assertEquals(MuxException.REFUSED_STREAM, failure.code());
    assertEquals(reason, failure.getMessage());
  }

  private static <T> T await(CompletableFuture<T> future) throws Exception {
    return future.get(5, TimeUnit.SECONDS);
  }

  private static Register.Builder registration() {
    return Register.newBuilder()
        .setProtocolVersion(ControlProtocolCodec.PROTOCOL_VERSION)
        .setEnvironmentId(ENV.value())
        .setDaemonInstanceId(INSTANCE.toString())
        .setToken("test-registration");
  }

  private static Envelope.Builder envelope(MessageType type) {
    return Envelope.newBuilder().setMessageType(type).setEnvironmentId(ENV.value());
  }

  private static Envelope ready() {
    return envelope(MessageType.READY)
        .setReady(
            Ready.newBuilder()
                .setDaemonVersion("1.2.3")
                .setHostInfo(
                    HostInfo.newBuilder()
                        .setOperatingSystem(OperatingSystem.LINUX)
                        .setArchitecture(Architecture.AMD64)
                        .setTimeZone("UTC")
                        .setUserName("daemon")
                        .setHomeDirectory("/opt/daemon-home")
                        .setTempDirectory("/tmp"))
                .setRuntimeStatus(
                    RuntimeSnapshot.newBuilder()
                        .setRevision(1)
                        .setStatus(
                            RuntimeBody.newBuilder()
                                .setDaemonVersion("1.2.3")
                                .setConfiguration(
                                    ConfigurationStatus.newBuilder().setAppliedVersion(0)))))
        .build();
  }

  private static Envelope publication() {
    return envelope(MessageType.TEMP_PUBLICATION)
        .setTempPublication(
            TempPublication.newBuilder()
                .setRequestId(UUID.randomUUID().toString())
                .setOperationId(UUID.randomUUID().toString())
                .setManagedEntryId(UUID.randomUUID().toString())
                .setFilename("result.txt")
                .setRelativePath("result.txt")
                .setSizeBytes(4)
                .setExpiresAtMs(1000)
                .setSha256("0".repeat(64))
                .setMediaType("text/plain"))
        .build();
  }

  private static final class FragmentingMuxInput extends InputStream {
    private final InputStream delegate;
    private int scalarReads;
    private int bulkReads;
    private int firstRequest;
    private int secondRequest;

    private FragmentingMuxInput(InputStream delegate) {
      this.delegate = delegate;
    }

    @Override
    public int read() throws IOException {
      scalarReads++;
      return delegate.read();
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
      switch (++bulkReads) {
        case 1 -> {
          firstRequest = length;
          // The frame was sent as one Mux DATA; expose only two header bytes on the first read.
          length = Math.min(length, 2);
        }
        case 2 -> secondRequest = length;
        default -> {}
      }
      return delegate.read(bytes, offset, length);
    }
  }

  private static final class Sessions implements DaemonSessions, DaemonSession {
    private final DaemonAdmission.Admitted admitted =
        new DaemonAdmission.Admitted(ENV, INSTANCE.toString(), GENERATION);
    private final CompletableFuture<EnvironmentIdeStream> ide = new CompletableFuture<>();
    private final CompletableFuture<Envelope> received = new CompletableFuture<>();
    private boolean reject;
    private boolean retry;
    private RuntimeException openFailure;
    private DaemonRegistration registration;
    private DaemonAdmission.Admitted abandoned;
    private Runnable revoke;
    private int admissionAttempts;
    private volatile boolean ready;
    private volatile Set<String> enabled = Set.of();
    private final CompletableFuture<Set<String>> applied = new CompletableFuture<>();
    private final CompletableFuture<Envelope> update = new CompletableFuture<>();
    private boolean closed;

    @Override
    public Optional<UUID> routeGeneration(EnvironmentId environmentId) {
      assertEquals(ENV, environmentId);
      return Optional.of(GENERATION);
    }

    @Override
    public DaemonAdmission admit(DaemonRegistration request, Runnable closeTransport) {
      registration = request;
      revoke = closeTransport;
      admissionAttempts++;
      if (retry) {
        return new DaemonAdmission.RetryLater();
      }
      return reject ? new DaemonAdmission.Rejected() : admitted;
    }

    @Override
    public void abandon(DaemonAdmission.Admitted admission) {
      abandoned = admission;
    }

    @Override
    public DaemonSession open(
        DaemonAdmission.Admitted admission,
        DaemonControlChannel control,
        EnvironmentIdeStream streams) {
      assertSame(admitted, admission);
      if (openFailure != null) {
        throw openFailure;
      }
      ide.complete(streams);
      return this;
    }

    @Override
    public void receive(Envelope message) {
      if (message.getMessageType() == MessageType.READY) {
        ready = true;
        received.complete(message);
      } else if (message.getMessageType() == MessageType.UPDATE_RESULT) {
        update.complete(message);
      }
    }

    @Override
    public boolean isReady() {
      return ready;
    }

    @Override
    public boolean applyCapabilities(DaemonControlChannel channel, Set<String> selection) {
      enabled = selection;
      return applied.complete(selection);
    }

    @Override
    public void capabilitiesClosed(DaemonControlChannel channel) {
      enabled = Set.of();
    }

    @Override
    public boolean supports(String capability) {
      return ready && enabled.contains(capability);
    }

    @Override
    public void close() {
      revoke.run();
    }

    @Override
    public void closed() {
      closed = true;
    }
  }

  private static final class Connection implements AutoCloseable {
    private final RelayConnections relays = new RelayConnections();
    private final CompletableFuture<Void> finished = new CompletableFuture<>();
    private final CompletableFuture<Daemon> relay = new CompletableFuture<>();
    private final CompletableFuture<MuxStream> relayStream = new CompletableFuture<>();
    private final CompletableFuture<P2pSignal> signal = new CompletableFuture<>();
    private final MuxSession peer;
    private final byte[] peerKey;
    private volatile TempPublication receiptedReport;

    private Connection(byte[] auth, Sessions sessions) throws Exception {
      var keys = KeyPairGenerator.getInstance("X25519");
      var studioKeyPair = keys.generateKeyPair();
      var daemonKeyPair = keys.generateKeyPair();
      var studioKey = studioKeyPair.getPrivate();
      var daemonKey = daemonKeyPair.getPrivate();
      peerKey = X25519TestKeys.rawPublicKey(daemonKeyPair.getPublic());
      var address = InetAddress.getLoopbackAddress();
      try (var listener = new ServerSocket(0, 1, address)) {
        var daemon = new Socket(address, listener.getLocalPort());
        var studio = MuxTestPair.carrier(listener.accept());
        peer =
            MuxSession.initiateNoise(
                MuxTestPair.carrier(daemon),
                daemonKey,
                X25519TestKeys.rawPublicKey(studioKeyPair.getPublic()),
                auth);
        Thread.startVirtualThread(
            () -> {
              try (var timers = new ScheduledThreadPoolExecutor(1)) {
                timers.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
                DaemonMuxSession.run(
                    studio,
                    studioKey,
                    sessions,
                    ENV,
                    timers,
                    relays,
                    (identity, stream) -> {
                      try {
                        stream.acknowledge(EMPTY);
                        relayStream.complete(stream);
                        relay.complete(identity);
                      } catch (IOException error) {
                        relay.completeExceptionally(error);
                      }
                    },
                    (identity, report) -> report.equals(receiptedReport) ? RECEIPT : null,
                    (identity, message) -> signal.complete(message),
                    DEPLOYMENT);
                finished.complete(null);
              } catch (Throwable error) {
                finished.completeExceptionally(error);
              }
            });
      }
    }

    private MuxStream openControl() throws IOException {
      var stream = peer.open("control", 1, EMPTY);
      assertArrayEquals(EMPTY, stream.awaitAcknowledgment());
      return stream;
    }

    @Override
    public void close() {
      peer.close();
    }
  }
}
