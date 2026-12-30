package fun.fengwk.kkstudio.platform.daemon.server;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFrameReader.readControlFrame;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.ENVIRONMENT_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.INSTANCE_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.TOKEN;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.registration;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCall;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest.Execution;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.Fixture;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.RecordingListener;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Uses real framed control and CLI IPC; registration and the execution authorization store are
 * fixtures.
 */
@EnabledIfEnvironmentVariable(named = "KK_EXECUTION_TEST_PEER", matches = ".+")
@EnabledIfEnvironmentVariable(named = "KK_EXECUTION_TEST_CLI", matches = ".+")
class ExecutionControlInteropTest {
  private static final UUID DEPLOYMENT_ID = UUID.fromString("b85bd4f5-1657-4949-9f3c-209e2c3cebd1");

  @TempDir Path workdir;

  @Test
  void bashChildReceivesStudioResultAndReportsSubsequentDenial() throws Exception {
    var calls = new AtomicInteger();
    var downloads = new AtomicInteger();
    var pluginBytes = new byte[] {42, 0, 127, -1};
    var download = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    download.createContext(
        "/media",
        exchange -> {
          try (exchange) {
            assertEquals("GET", exchange.getRequestMethod());
            assertEquals("fixture", exchange.getRequestHeaders().getFirst("X-Signed"));
            downloads.incrementAndGet();
            exchange.sendResponseHeaders(200, pluginBytes.length);
            exchange.getResponseBody().write(pluginBytes);
          }
        });
    String downloadUrl = "http://127.0.0.1:" + download.getAddress().getPort() + "/media";
    String pluginResult =
        new JsonMapper()
            .writeValueAsString(
                Map.of(
                    "error",
                    false,
                    "contents",
                    List.of(
                        Map.of(
                            "type",
                            "download",
                            "url",
                            downloadUrl,
                            "headers",
                            Map.of("X-Signed", "fixture"),
                            "size",
                            Integer.toString(pluginBytes.length),
                            "sha256",
                            HexFormat.of()
                                .formatHex(
                                    MessageDigest.getInstance("SHA-256").digest(pluginBytes)),
                            "mimeType",
                            "application/octet-stream"))));
    String cwd = workdir.toRealPath().toString();
    Path processWorkdir = Files.createDirectories(workdir.resolve("process-workdir")).toRealPath();
    var execution = new Execution(9007199254740995L, 9007199254740996L, cwd);
    var fixture =
        new Fixture(
            Runnable::run,
            Clock.systemUTC(),
            (source, call) -> {
              assertEquals(ENVIRONMENT_ID, source);
              assertEquals(execution.executionId(), call.getExecution().getExecutionId());
              assertEquals(execution.controlId(), call.getExecution().getControlId());
              assertEquals(execution.cwd(), call.getExecution().getCwd());
              if ("cli.capabilities".equals(call.getOperation())) {
                assertEquals(0, call.getArgsCount());
                return ExecutionResult.newBuilder()
                    .setResultJson("{\"operations\":[\"mcp.list\",\"mcp.call\"]}")
                    .build();
              }
              if ("mcp.list".equals(call.getOperation())) {
                assertEquals(List.of("local"), call.getArgsList());
                return ExecutionResult.newBuilder().setResultJson("{\"server\":\"local\"}").build();
              }
              if ("mcp.call".equals(call.getOperation())) {
                assertEquals(List.of("user:fixture", "--tool", "media"), call.getArgsList());
                return ExecutionResult.newBuilder().setResultJson(pluginResult).build();
              }
              assertEquals("space.show", call.getOperation());
              assertEquals(0, call.getArgsCount());
              return calls.incrementAndGet() == 1
                  ? ExecutionResult.newBuilder()
                      .setResultJson("{\"space\":\"interop-space\"}")
                      .build()
                  : ExecutionResult.newBuilder()
                      .setErrorCode(ExecutionErrorCode.EXECUTION_FORBIDDEN)
                      .build();
            });
    download.start();
    try (var listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      listener.setSoTimeout(5000);
      Path peerOutput = workdir.resolve("peer.log");
      var builder =
          new ProcessBuilder(
                  System.getenv("KK_EXECUTION_TEST_PEER"),
                  "-test.v",
                  "-test.run=^TestExecutionControlPeer$")
              .redirectErrorStream(true)
              .redirectOutput(peerOutput.toFile());
      builder
          .environment()
          .put("KK_EXECUTION_TEST_CONTROL", "127.0.0.1:" + listener.getLocalPort());
      builder.environment().put("KK_EXECUTION_TEST_ENVIRONMENT", ENVIRONMENT_ID.value().toString());
      builder.environment().put("KK_EXECUTION_TEST_DEPLOYMENT_ID", DEPLOYMENT_ID.toString());
      var peer = builder.start();
      try {
        try (var conn = listener.accept()) {
          conn.setSoTimeout(5000);
          var admission =
              assertInstanceOf(
                  DaemonAdmission.Admitted.class,
                  fixture.server.admit(registration(ENVIRONMENT_ID, TOKEN, INSTANCE_ID), () -> {}));
          var frames = channel(conn);
          var session = fixture.server.open(admission, frames, null);
          while (!session.isReady()) {
            receive(conn, session);
          }
          // The fixture supplies its own MCP execution handler; exec is not needed for Studio
          // calls.
          assertTrue(session.applyCapabilities(frames, Set.of("process.exec", "mcp")));
          // The first call succeeds. An unscoped call never reaches Studio, and the same active
          // handle receives a structured denial on the next authorized IPC request.
          var command =
              "kk-cli space profile show || exit 2; "
                  + "if env -u KK_EXECUTION_HANDLE kk-cli space profile show; then exit 3; fi; "
                  + "if kk-cli space profile show; then exit 4; fi; "
                  + "kk-cli mcp call local --tool outputs > mcp-paths || exit 5; "
                  + "kk-cli mcp call user:fixture --tool media > plugin-path || exit 6; "
                  // Force process.exec to spill independently of the CLI result files.
                  + "printf '%060000d\\n' 0";
          var arguments =
              new JsonMapper()
                  .writeValueAsString(
                      Map.of("command", command, "workdir", processWorkdir.toString()));
          var request =
              new EnvironmentCapabilityExecutionRequest(
                  EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.PROCESS_EXEC),
                  new EnvironmentCapabilityCall(execution.executionId().toString(), arguments),
                  Duration.ofSeconds(5),
                  null,
                  execution,
                  null);
          var result = new RecordingListener();
          fixture.server.invoke(ENVIRONMENT_ID, request, result);
          while (result.completed == null && result.error == null) {
            receive(conn, session);
          }
          assertNull(result.error);
          assertTrue(result.completedText().contains("interop-space"));
          assertTrue(result.completedText().contains("valid execution handle"));
          assertTrue(result.completedText().contains("not permitted"));
          assertEquals(2, calls.get());
          var mcpPaths = Files.readAllLines(processWorkdir.resolve("mcp-paths"));
          assertEquals(2, mcpPaths.size(), mcpPaths.toString());
          assertAll(
              () ->
                  assertMaterialized(
                      cwd,
                      mcpPaths.getFirst(),
                      "mcp payload\n".repeat(6000).getBytes(StandardCharsets.UTF_8)),
              () -> assertMaterialized(cwd, mcpPaths.getLast(), new byte[] {0, 1, 127, -1}),
              () ->
                  assertMaterialized(
                      cwd,
                      Files.readString(processWorkdir.resolve("plugin-path")).strip(),
                      pluginBytes));
          assertEquals(1, downloads.get());
          String spill =
              new JsonMapper()
                  .readTree(result.completed.detailsJson())
                  .path("textOutput")
                  .path("path")
                  .asText();
          Path spillPath = Path.of(spill);
          Path tempRoot =
              Path.of(
                  cwd, ".kk-studio", "temp", DEPLOYMENT_ID.toString(), ENVIRONMENT_ID.toString());
          assertTrue(
              spillPath.isAbsolute() && spillPath.startsWith(tempRoot),
              () -> spillPath + " not under " + tempRoot);
          assertEquals("output.log", spillPath.getFileName().toString());
          assertTrue(Files.readString(spillPath).endsWith("0".repeat(60000) + "\n"));
          assertTrue(Files.notExists(processWorkdir.resolve(".kk-studio")));
        }
        assertTrue(peer.waitFor(5, TimeUnit.SECONDS), "Go peer did not exit");
        assertEquals(0, peer.exitValue());
      } catch (IOException error) {
        throw new IOException(
            "interop transport failed; Go peer: " + Files.readString(peerOutput), error);
      } finally {
        if (peer.isAlive()) {
          peer.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
        fixture.server.drain();
      }
    } finally {
      download.stop(0);
    }
  }

  private static void assertMaterialized(String cwd, String output, byte[] expected)
      throws IOException {
    Path root =
        Path.of(cwd, ".kk-studio", "temp", DEPLOYMENT_ID.toString(), ENVIRONMENT_ID.toString());
    Path path = Path.of(output);
    assertTrue(path.isAbsolute() && path.startsWith(root), () -> path + " not under " + root);
    assertEquals(2, root.relativize(path).getNameCount(), "expected an entry directory and a file");
    assertArrayEquals(expected, Files.readAllBytes(path));
  }

  private static void receive(Socket socket, DaemonSession session) throws IOException {
    Envelope frame = readControlFrame(socket.getInputStream());
    assertNotNull(frame, "peer closed its control stream");
    session.receive(frame);
  }

  private static DaemonControlChannel channel(Socket socket) {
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
}
