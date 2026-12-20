package fun.fengwk.kkstudio.platform.daemon.server;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFrameReader.readControlFrame;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.ENVIRONMENT_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.INSTANCE_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.TOKEN;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.readyEnvelope;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.registration;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import fun.fengwk.kkstudio.platform.daemon.DaemonCapabilityConfigurationStatus;
import fun.fengwk.kkstudio.platform.daemon.DaemonRuntimeStatus;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilityConfigResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.DaemonConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.LspConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.LspServer;
import fun.fengwk.kkstudio.platform.daemon.protocol.McpConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.McpServer;
import fun.fengwk.kkstudio.platform.daemon.protocol.McpStdio;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.Fixture;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Sends Java-generated config and proxy frames to the Go production configuration hooks. */
class CapabilityConfigurationInteropTest {
  @TempDir Path workdir;

  @Test
  void badLspDoesNotBlockValidMcpAndProductionProxyApply() throws Exception {
    Path root = repositoryRoot();
    Path peerBinary = workdir.resolve("kk-cli-config-peer.test");
    Path peerLog = workdir.resolve("peer.log");
    compilePeer(root, peerBinary, peerLog);

    var lspPayload =
        LspConfiguration.newBuilder()
            .addServers(LspServer.newBuilder().setId("go").addCommand("go").addExtensions("../go"))
            .build()
            .toByteString();
    var mcpPayload =
        McpConfiguration.newBuilder()
            .addServers(
                McpServer.newBuilder()
                    .setId("fixture")
                    .setStdio(
                        McpStdio.newBuilder()
                            .addCommand(peerBinary.toString())
                            .addCommand("-test.run=^TestCapabilityConfigMCPServer$")
                            .putEnv("KK_CAPABILITY_CONFIG_MCP_SERVER", "1")))
            .build()
            .toByteString();
    var snapshot =
        new EnvironmentConfigSnapshot(
            7L,
            DaemonConfiguration.newBuilder()
                .setBashExecutable("/bin/bash")
                .setProxyUrl("http://127.0.0.1:18080")
                .build(),
            Map.of("lsp", lspPayload, "mcp", mcpPayload));

    try (var listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      listener.setSoTimeout(10_000);
      Path peerOutput = workdir.resolve("peer.log");
      ProcessBuilder builder =
          new ProcessBuilder(peerBinary.toString(), "-test.run=^TestCapabilityConfigInteropPeer$")
              .redirectErrorStream(true)
              .redirectOutput(peerOutput.toFile());
      builder
          .environment()
          .put("KK_CAPABILITY_CONFIG_CONTROL", "127.0.0.1:" + listener.getLocalPort());
      Process peer = builder.start();
      try (Socket socket = listener.accept()) {
        socket.setSoTimeout(10_000);
        Fixture fixture = new Fixture();
        fixture.configs.put(ENVIRONMENT_ID, snapshot);
        var control = new SocketControlChannel(socket);
        var admission =
            assertInstanceOf(
                DaemonAdmission.Admitted.class,
                fixture.server.admit(registration(ENVIRONMENT_ID, TOKEN, INSTANCE_ID), () -> {}));
        var session = fixture.server.open(admission, control, null);
        session.receive(readyEnvelope(1L, new DaemonRuntimeStatus("1.0.9", null)));
        var selected = new HashSet<>(Fixture.enabledCapabilities());
        selected.add("mcp");
        session.applyCapabilities(control, selected);

        var results = new HashSet<String>();
        for (int i = 0; i < 2; i++) {
          Envelope response;
          try {
            response = readControlFrame(socket.getInputStream());
          } catch (IOException error) {
            throw new IOException(
                "Go configuration peer closed the control stream: " + read(peerOutput), error);
          }
          assertNotNull(response, "Go peer closed before returning both config results");
          assertEquals(133, response.getMessageTypeValue());
          CapabilityConfigResult result = response.getCapabilityConfigResult();
          session.receive(response);
          results.add(result.getCapability());
          if (result.getCapability().equals("lsp")) {
            assertEquals("VALIDATION_FAILED", result.getCode());
            assertEquals("lsp.servers.go.extensions", result.getField());
          } else {
            assertEquals("mcp", result.getCapability());
            assertEquals("", result.getCode());
            assertEquals("", result.getField());
          }
          assertEquals(7L, result.getVersion());
        }
        assertEquals(Set.of("lsp", "mcp"), results);
        var configurations =
            fixture
                .server
                .runtimeStatus(ENVIRONMENT_ID)
                .orElseThrow()
                .status()
                .capabilityConfigurations();
        for (String capability : Set.of("lsp", "mcp")) {
          DaemonCapabilityConfigurationStatus status =
              configurations.stream()
                  .filter(item -> item.capability().equals(capability))
                  .findFirst()
                  .orElseThrow();
          if (capability.equals("lsp")) {
            assertNotNull(status.error());
            assertEquals(7L, status.error().version());
            assertEquals("VALIDATION_FAILED", status.error().code());
          } else {
            assertEquals(7L, status.appliedVersion());
            assertNull(status.error());
          }
        }
      } finally {
        if (!peer.waitFor(10, TimeUnit.SECONDS)) {
          peer.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
      }
      assertEquals(0, peer.exitValue(), () -> read(peerOutput));
    }
  }

  private static void compilePeer(Path root, Path binary, Path output) throws Exception {
    ProcessBuilder builder =
        new ProcessBuilder("go", "test", "-c", "-o", binary.toString(), "./cmd/kk-cli")
            .directory(root.resolve("environment").toFile())
            .redirectErrorStream(true)
            .redirectOutput(output.toFile());
    Process process = builder.start();
    assertTrue(process.waitFor(90, TimeUnit.SECONDS), "Go interop peer compilation timed out");
    assertEquals(0, process.exitValue(), () -> read(output));
  }

  private static Path repositoryRoot() throws IOException {
    Path current = Path.of(System.getProperty("user.dir")).toRealPath();
    while (current != null && !Files.isRegularFile(current.resolve("environment/go.mod"))) {
      current = current.getParent();
    }
    if (current == null) {
      throw new IOException("could not locate repository environment/go.mod");
    }
    return current;
  }

  private static String read(Path path) {
    try {
      return Files.exists(path) ? Files.readString(path) : "no process output";
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    }
  }

  private static final class SocketControlChannel implements DaemonControlChannel {
    private final Socket socket;

    private SocketControlChannel(Socket socket) {
      this.socket = socket;
    }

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
  }
}
