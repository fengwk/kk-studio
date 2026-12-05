package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCall;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.DaemonConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.ImageInputTier;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonAdmission;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonControlChannel;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonLeaseStore;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonOfferResult;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonRegistration;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonResourceTicketService;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonSession;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentConfigSnapshot;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentServerSettings;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentSessionListener;
import fun.fengwk.kkstudio.platform.daemon.server.ExecutionCallHandler;
import fun.fengwk.kkstudio.platform.daemon.server.LeaseBindResult;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime.Lease;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogSnapshot;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Runs the real Go daemon execution peer and compiled kk-cli against Java plugin operations. */
@EnabledOnOs({OS.LINUX, OS.MAC})
class PluginCliDaemonPeerInteropTest {
  private static final EnvironmentId ENVIRONMENT =
      EnvironmentId.parse("11111111-1111-4111-8111-111111111111");
  private static final UUID INSTANCE = UUID.fromString("33333333-3333-4333-8333-333333333333");
  private static final UUID ACTOR = UUID.fromString("44444444-4444-4444-8444-444444444444");
  private static final UUID OTHER_ACTOR = UUID.fromString("55555555-5555-4555-8555-555555555555");
  private static final UUID EXECUTION_ID = UUID.fromString("66666666-6666-4666-8666-666666666666");
  private static final UUID TURN_ID = UUID.fromString("77777777-7777-4777-8777-777777777777");
  private static final String REGISTRATION_TOKEN = "interop-registration-token";

  @TempDir Path workdir;

  @Test
  void goDaemonAndActualCliListAndCallOnlyTheAdmittedActorsPlugin() throws Exception {
    ObjectMapper json = new ObjectMapper();
    PluginCatalogRuntime catalog = mock(PluginCatalogRuntime.class);
    Lease lease = mock(Lease.class);
    PluginCatalogSnapshot snapshot = mock(PluginCatalogSnapshot.class);
    PluginTool ownedTool = mock(PluginTool.class);
    PluginTool hiddenTool = mock(PluginTool.class);
    when(catalog.acquire(ACTOR)).thenReturn(lease);
    when(catalog.acquire(ACTOR, "owned-plugin")).thenReturn(lease);
    var actorDefaultLease = mock(Lease.class);
    var actorDefaultSnapshot = mock(PluginCatalogSnapshot.class);
    var otherLease = mock(Lease.class);
    var otherSnapshot = mock(PluginCatalogSnapshot.class);
    when(catalog.acquire(ACTOR, "hidden-plugin")).thenReturn(actorDefaultLease);
    when(actorDefaultLease.snapshot()).thenReturn(actorDefaultSnapshot);
    when(actorDefaultSnapshot.pluginTools("hidden-plugin")).thenReturn(List.of());
    when(catalog.acquire(OTHER_ACTOR, "hidden-plugin")).thenReturn(otherLease);
    when(otherLease.snapshot()).thenReturn(otherSnapshot);
    when(otherSnapshot.pluginTools("hidden-plugin")).thenReturn(List.of(hiddenTool));
    when(lease.snapshot()).thenReturn(snapshot);
    when(snapshot.configuredPlugins())
        .thenReturn(List.of(configured("owned-plugin", mock(PluginInstance.class))));
    when(snapshot.pluginTools("owned-plugin")).thenReturn(List.of(ownedTool));
    when(ownedTool.definition()).thenReturn(definition("echo"));
    when(ownedTool.execute(any()))
        .thenReturn(
            new PluginTool.Result(
                List.of(new TextResultContent("owner-plugin-result")), false, "{}"));
    when(hiddenTool.definition()).thenReturn(definition("echo"));
    when(hiddenTool.execute(any()))
        .thenReturn(
            new PluginTool.Result(
                List.of(new TextResultContent("other-owner-result")), false, "{}"));

    UUID sessionId = UUID.fromString("88888888-8888-4888-8888-888888888888");
    var admittedExecution =
        new ExecutionLookup.Execution(
            TURN_ID,
            ACTOR,
            sessionId,
            UUID.randomUUID(),
            UUID.randomUUID(),
            ENVIRONMENT.value(),
            "/tmp");
    PluginRegistry pluginRegistry = registry("owned-plugin", "hidden-plugin");
    ExecutionCallHandler calls =
        new ExecutionOperations(
            ignored -> Optional.of(admittedExecution),
            List.of(
                new PluginListOperation(catalog, pluginRegistry, json),
                new PluginCallOperation(catalog, pluginRegistry, json)));
    var server = environmentServer(calls);
    Path cli = buildGoArtifact("kk-cli", List.of("go", "build"));
    Path peerBinary = buildGoArtifact("kk-cli-peer", List.of("go", "test", "-c"));

    try (var listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      listener.setSoTimeout(10000);
      Path peerLog = workdir.resolve("peer.log");
      var peerBuilder =
          new ProcessBuilder(
                  peerBinary.toString(), "-test.v", "-test.run=^TestExecutionControlPeer$")
              .redirectErrorStream(true)
              .redirectOutput(peerLog.toFile());
      peerBuilder
          .environment()
          .put("KK_EXECUTION_TEST_CONTROL", "127.0.0.1:" + listener.getLocalPort());
      peerBuilder
          .environment()
          .put("KK_EXECUTION_TEST_ENVIRONMENT", ENVIRONMENT.value().toString());
      peerBuilder.environment().put("KK_EXECUTION_TEST_CLI", cli.toString());
      Process peer = peerBuilder.start();
      try (var connection = listener.accept()) {
        connection.setSoTimeout(10000);
        var admission =
            assertInstanceOf(
                DaemonAdmission.Admitted.class,
                server.admit(
                    new DaemonRegistration(
                        ENVIRONMENT, REGISTRATION_TOKEN, INSTANCE, new byte[32], null),
                    () -> {}));
        var session = server.open(admission, controlChannel(connection), null);
        while (!session.isReady()) {
          receive(connection, session);
        }

        Files.writeString(workdir.resolve("value.txt"), "hello\nworld\n");
        String command =
            "set +e; "
                + quote(cli.toString())
                + " plugin list --all-parameters; list_status=$?; "
                + quote(cli.toString())
                + " plugin call owned-plugin.echo --value @value.txt; owner_status=$?; "
                + quote(cli.toString())
                + " plugin call hidden-plugin.echo --args '{}'; hidden_status=$?; "
                + "printf '\\nPLUGIN_STATUS=%s,%s,%s\\n' \"$list_status\" \"$owner_status\" \"$hidden_status\"";
        var arguments =
            json.writeValueAsString(
                Map.of("command", command, "workdir", workdir.toRealPath().toString()));
        var executionRequest =
            new EnvironmentCapabilityExecutionRequest(
                EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.PROCESS_EXEC),
                new EnvironmentCapabilityCall(EXECUTION_ID.toString(), arguments),
                Duration.ofSeconds(30),
                null,
                new EnvironmentCapabilityExecutionRequest.Execution(EXECUTION_ID, TURN_ID));
        var listenerResult = new RecordingResult();
        server.invoke(ENVIRONMENT, executionRequest, listenerResult);
        while (listenerResult.completed.get() == null && listenerResult.error.get() == null) {
          receive(connection, session);
        }
        assertNull(listenerResult.error.get());
        var result = listenerResult.completed.get();
        assertNotNull(result);
        String output = text(result);
        assertTrue(output.contains("owned-plugin.echo"), output);
        assertTrue(output.contains("owner-plugin-result"), output);
        assertTrue(output.contains("\"target\":\"hidden-plugin\""), output);
        assertTrue(output.contains("tool execution failed"), output);
        assertTrue(output.contains("PLUGIN_STATUS=0,0,1"), output);
        var request = ArgumentCaptor.forClass(PluginTool.Request.class);
        verify(ownedTool).execute(request.capture());
        assertEquals(
            "hello\nworld\n",
            json.readTree(request.getValue().argumentsJson()).get("value").asText());
        assertEquals(sessionId, request.getValue().sessionId());
        assertTrue(request.getValue().operationId().length() > 0);
        verify(hiddenTool, never()).execute(any());
        verify(snapshot, never()).pluginTools("hidden-plugin");
        verify(catalog).acquire(ACTOR);
        verify(catalog).acquire(ACTOR, "owned-plugin");
        verify(catalog).acquire(ACTOR, "hidden-plugin");
        verify(catalog, never()).acquire(OTHER_ACTOR);
        verify(catalog, never()).acquire(OTHER_ACTOR, "hidden-plugin");
        server.drain();
        assertTrue(peer.waitFor(10, TimeUnit.SECONDS), "Go daemon execution peer did not exit");
        assertEquals(0, peer.exitValue(), Files.readString(peerLog));
      } finally {
        if (peer.isAlive()) {
          peer.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
        server.drain();
      }
    }
  }

  private EnvironmentDaemonServer environmentServer(ExecutionCallHandler calls) {
    var configuration =
        DaemonConfiguration.newBuilder()
            .setStudioUrl("https://studio.example.org")
            .setBashExecutable("/bin/bash")
            .build();
    return new EnvironmentDaemonServer(
        new FakeLeaseStore(),
        environment -> Optional.of(new EnvironmentConfigSnapshot(0, configuration)),
        new EnvironmentSessionListener() {
          @Override
          public void onEnvironmentReady(EnvironmentId environmentId) {}
        },
        (environmentId, result) -> {},
        mock(DaemonResourceTicketService.class),
        () ->
            new EnvironmentServerSettings(
                Duration.ofSeconds(60), 16L * 1024 * 1024, ImageInputTier.P720, 259200, 1800),
        Runnable::run,
        (environmentId, invocationId) -> false,
        Clock.systemUTC(),
        calls);
  }

  private Path buildGoArtifact(String name, List<String> goCommand)
      throws IOException, InterruptedException {
    Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
    while (root != null && !Files.isDirectory(root.resolve("daemon/cmd/kk-cli"))) {
      root = root.getParent();
    }
    if (root == null) {
      throw new IOException("could not locate daemon/cmd/kk-cli from test working directory");
    }
    Path source = root.resolve("daemon/cmd/kk-cli");
    Path output = workdir.resolve(name);
    Path log = workdir.resolve(name + ".build.log");
    var command = new ArrayList<>(goCommand);
    command.addAll(List.of("-o", output.toString(), "."));
    var builder =
        new ProcessBuilder(command)
            .directory(source.toFile())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile());
    builder.environment().put("CGO_ENABLED", "0");
    Process process = builder.start();
    try {
      if (!process.waitFor(2, TimeUnit.MINUTES) || process.exitValue() != 0) {
        throw new IOException("could not build Go interop artifact: " + Files.readString(log));
      }
    } finally {
      if (process.isAlive()) {
        process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
      }
    }
    return output;
  }

  private static void receive(Socket socket, DaemonSession session) throws IOException {
    Envelope envelope = ControlProtocolCodec.readFrame(socket.getInputStream());
    assertNotNull(envelope, "Go peer closed the control stream");
    session.receive(envelope);
  }

  private static DaemonControlChannel controlChannel(Socket socket) {
    return new DaemonControlChannel() {
      @Override
      public synchronized DaemonOfferResult offer(Envelope envelope) {
        if (socket.isClosed()) {
          return DaemonOfferResult.CLOSED;
        }
        try {
          socket.getOutputStream().write(ControlProtocolCodec.encodeFrame(envelope));
          return DaemonOfferResult.ACCEPTED;
        } catch (IOException error) {
          throw new UncheckedIOException(error);
        }
      }

      @Override
      public void drain() {
        close();
      }

      @Override
      public void closeAfterFlush() {
        close();
      }

      @Override
      public void close() {
        try {
          socket.close();
        } catch (IOException error) {
          throw new UncheckedIOException(error);
        }
      }
    };
  }

  private static PluginRegistry registry(String... pluginIds) {
    List<Plugin> registrations =
        Arrays.stream(pluginIds)
            .map(
                pluginId -> {
                  Plugin plugin = mock(Plugin.class);
                  when(plugin.descriptor())
                      .thenReturn(new PluginDescriptor(pluginId, "Plugin", "1"));
                  return plugin;
                })
            .toList();
    return new PluginRegistry(registrations);
  }

  private static PluginTool.Definition definition(String name) {
    return new PluginTool.Definition(
        name,
        "Echo a value",
        new InputSchema("Arguments", Map.of("value", new StringSchema("Value")), Set.of(), false));
  }

  private static PluginCatalogSnapshot.ConfiguredPlugin configured(
      String pluginId, PluginInstance instance) {
    return new PluginCatalogSnapshot.ConfiguredPlugin(
        new PluginDescriptor(pluginId, "Plugin", "1"), new PluginConfig(1, "{}"), instance);
  }

  private static String text(EnvironmentCapabilityResult result) {
    StringBuilder output = new StringBuilder();
    for (var content : result.contents()) {
      if (content instanceof TextResultContent text) {
        output.append(text.text());
      }
    }
    return output.toString();
  }

  private static String quote(String value) {
    return "'" + value.replace("'", "'\\''") + "'";
  }

  private static final class RecordingResult implements EnvironmentCapabilityExecutionListener {
    private final AtomicReference<EnvironmentCapabilityResult> completed = new AtomicReference<>();
    private final AtomicReference<Throwable> error = new AtomicReference<>();

    @Override
    public void onComplete(EnvironmentCapabilityResult result) {
      completed.set(result);
    }

    @Override
    public void onError(Throwable failure) {
      error.set(failure);
    }

    @Override
    public void onExitConfirmed() {}
  }

  private static final class FakeLeaseStore implements DaemonLeaseStore {
    private final UUID leaseToken = UUID.randomUUID();
    private final UUID routeGeneration = UUID.randomUUID();

    @Override
    public Optional<UUID> routeGeneration(EnvironmentId environmentId) {
      return Optional.empty();
    }

    @Override
    public LeaseBindResult tryAcquire(
        EnvironmentId environmentId,
        String registrationToken,
        UUID daemonInstanceId,
        byte[] daemonPublicKey,
        UUID expectedGeneration,
        Duration leaseDuration) {
      return new LeaseBindResult.Acquired(leaseToken, routeGeneration);
    }

    @Override
    public boolean markReady(
        EnvironmentId environmentId,
        UUID leaseToken,
        DaemonReadyMetadata readyMetadata,
        Duration leaseDuration) {
      return this.leaseToken.equals(leaseToken);
    }

    @Override
    public boolean heartbeat(EnvironmentId environmentId, UUID leaseToken, Duration leaseDuration) {
      return this.leaseToken.equals(leaseToken);
    }

    @Override
    public boolean runtimeStatusChanged(EnvironmentId environmentId, UUID leaseToken) {
      return this.leaseToken.equals(leaseToken);
    }

    @Override
    public boolean disconnect(
        EnvironmentId environmentId, UUID leaseToken, Duration graceDuration) {
      return this.leaseToken.equals(leaseToken);
    }

    @Override
    public boolean release(EnvironmentId environmentId, UUID leaseToken) {
      return this.leaseToken.equals(leaseToken);
    }

    @Override
    public boolean holdsReadyLease(EnvironmentId environmentId, UUID leaseToken) {
      return this.leaseToken.equals(leaseToken);
    }

    @Override
    public boolean hasActiveLeaseToken(EnvironmentId environmentId, UUID leaseToken) {
      return this.leaseToken.equals(leaseToken);
    }
  }
}
