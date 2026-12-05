package fun.fengwk.kkstudio.platform.daemon.server;

import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.ENVIRONMENT_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.INSTANCE_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.TOKEN;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.registration;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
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
  @TempDir Path workdir;

  @Test
  void bashChildReceivesStudioResultAndReportsSubsequentDenial() throws Exception {
    var calls = new AtomicInteger();
    var execution = new Execution(UUID.randomUUID(), UUID.randomUUID());
    var fixture =
        new Fixture(
            Runnable::run,
            Clock.systemUTC(),
            (source, call) -> {
              assertEquals(ENVIRONMENT_ID, source);
              assertEquals(
                  execution.executionId().toString(), call.getExecution().getExecutionId());
              assertEquals(execution.turnId().toString(), call.getExecution().getTurnId());
              assertEquals("env.list", call.getOperation());
              assertEquals(0, call.getArgsCount());
              return calls.incrementAndGet() == 1
                  ? ExecutionResult.newBuilder()
                      .setResultJson("{\"environments\":[{\"name\":\"interop-environment\"}]}")
                      .build()
                  : ExecutionResult.newBuilder()
                      .setErrorCode(ExecutionErrorCode.EXECUTION_FORBIDDEN)
                      .build();
            });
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
      var peer = builder.start();
      try {
        try (var conn = listener.accept()) {
          conn.setSoTimeout(5000);
          var admission =
              assertInstanceOf(
                  DaemonAdmission.Admitted.class,
                  fixture.server.admit(registration(ENVIRONMENT_ID, TOKEN, INSTANCE_ID), () -> {}));
          var session = fixture.server.open(admission, channel(conn), null);
          while (!session.isReady()) {
            receive(conn, session);
          }
          // The first call succeeds. An unscoped call never reaches Studio, and the same active
          // handle receives a structured denial on the next authorized IPC request.
          var command =
              "kk-cli env list || exit 2; "
                  + "if env -u KK_EXECUTION_HANDLE kk-cli env list; then exit 3; fi; "
                  + "if kk-cli env list; then exit 4; fi";
          var arguments =
              new JsonMapper()
                  .writeValueAsString(
                      Map.of("command", command, "workdir", workdir.toRealPath().toString()));
          var request =
              new EnvironmentCapabilityExecutionRequest(
                  EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.PROCESS_EXEC),
                  new EnvironmentCapabilityCall(execution.executionId().toString(), arguments),
                  Duration.ofSeconds(5),
                  null,
                  execution);
          var result = new RecordingListener();
          fixture.server.invoke(ENVIRONMENT_ID, request, result);
          while (result.completed == null && result.error == null) {
            receive(conn, session);
          }
          assertNull(result.error);
          assertTrue(result.completedText().contains("interop-environment"));
          assertTrue(result.completedText().contains("valid execution handle"));
          assertTrue(result.completedText().contains("not permitted"));
          assertEquals(2, calls.get());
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
    }
  }

  private static void receive(Socket socket, DaemonSession session) throws IOException {
    Envelope frame = ControlProtocolCodec.readFrame(socket.getInputStream());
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
