package fun.fengwk.kkstudio.platform.daemon.server;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFrameReader.readControlFrame;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.ENVIRONMENT_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolException;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.Fixture;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

class ExecutionCallDispatchTest {
  private static final String KEY = "11111111-2222-4333-8444-555555555555";

  private record Invocation(EnvironmentId environment, String id, ExecutionCall call) {}

  @Test
  void dispatchesOptionalOperandsWithTheirEnvelopeInvocationIds(@TempDir Path dir)
      throws Exception {
    var calls = optionalCalls();
    roundTripThroughGo(dir, calls);
    var received = new CopyOnWriteArrayList<Invocation>();
    var handler =
        new ExecutionCallHandler() {
          @Override
          public ExecutionResult handle(EnvironmentId environment, ExecutionCall call) {
            throw new AssertionError("missing invocation id");
          }

          @Override
          public ExecutionResult handle(EnvironmentId environment, String id, ExecutionCall call) {
            received.add(new Invocation(environment, id, call));
            return ExecutionResult.newBuilder().setResultJson("{}").build();
          }
        };
    var fixture = new Fixture(Runnable::run, Clock.systemUTC(), handler);
    try (var frames = Files.newInputStream(dir.resolve("go.frames"))) {
      var channel = fixture.connectReady("dispatch");
      int count = 0;
      for (var call : calls) {
        var request = envelope(call, ++count);
        var offered = new CountDownLatch(1);
        channel.afterOffer = offered::countDown;
        fixture.receive(channel, readControlFrame(frames));
        assertTrue(offered.await(2, TimeUnit.SECONDS), call.getOperation());
        assertEquals(count, channel.countOf(MessageType.EXECUTION_RESULT));
        assertEquals(count, received.size());
        assertEquals(
            new Invocation(ENVIRONMENT_ID, request.getInvocationId(), call), received.getLast());
      }
      assertEquals(-1, frames.read());
    } finally {
      fixture.server.drain();
    }
  }

  private static void roundTripThroughGo(Path dir, List<ExecutionCall> calls) throws Exception {
    try (var output = Files.newOutputStream(dir.resolve("java.frames"))) {
      int sequence = 0;
      for (var call : calls) {
        output.write(ControlProtocolCodec.encodeFrame(envelope(call, ++sequence)));
      }
    }
    var log = dir.resolve("peer.log");
    var builder =
        new ProcessBuilder(
                "go",
                "test",
                "-count=1",
                "-run",
                "^TestExecutionOptionalInterop$",
                "./internal/protocol")
            .directory(Path.of("../../../environment").toFile())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile());
    builder.environment().put("KK_TEST_EXECUTION_FRAMES", dir.toAbsolutePath().toString());
    var peer = builder.start();
    try {
      assertTrue(peer.waitFor(90, TimeUnit.SECONDS), "Go protocol peer timed out");
      assertEquals(0, peer.exitValue(), Files.readString(log));
    } finally {
      if (peer.isAlive()) {
        peer.descendants().forEach(ProcessHandle::destroyForcibly);
        peer.destroyForcibly().waitFor();
      }
    }
  }

  private static List<ExecutionCall> optionalCalls() {
    return List.of(
        call("space.list", "topics --from 2 --limit 5"),
        call("space.find", "name --in agents --from 2 --limit 5"),
        call("user.list", "agents --from 2 --limit 5"),
        call("user.find", "name --in environments --from 2 --limit 5"),
        call("group.create", "--name group --parent 2"),
        call("group.move", "1 --to 2 --expect-parent root --before 3"),
        call("group.move", "1 --to 2 --expect-parent root --after 3"),
        call("session.move", "1 --to 2 --expect-parent root --before 3"),
        call("session.move", "1 --to 2 --expect-parent root --after 3"),
        call(
            "session.create",
            "--title T --agent 2 --environment 3 --workspace-mode EXISTING --cwd /work --parent 4 --key "
                + KEY),
        call(
            "session.fork",
            "1 --at 2 --title T --environment 3 --workspace-mode EXISTING --cwd /work --parent 4 --key "
                + KEY),
        call("session.export", "1"),
        call("trash.list", "--from 2 --limit 5"),
        call("trash.delete", "1 --confirmation confirm"),
        call("thread.status", "1"),
        call("thread.history", "1 --from 2 --limit 5 --detail true"),
        call("thread.search", "query --in topics --from 2 --limit 5"),
        call("thread.settings", "1"),
        call("thread.jobs", "1"),
        call("thread.interactions", "1 --cursor 0:2"),
        call("thread.send", "1 --control 2 --message M --key " + KEY),
        call(
            "thread.send",
            "1 --head 2 --agent 3 --model model --attachments 4,5 --message M --key " + KEY),
        call("thread.wait", "1 --timeout 15 --key " + KEY),
        call("workspace.inspect", "1"),
        call("workspace.checkpoint", "1 --entry 2"),
        call("workspace.diff", "1 --from 2 --to 3"),
        call("workspace.rebuild", "1 --confirmation confirm"),
        call("schedule.list", "--from 2 --limit 5"),
        call(
            "schedule.create",
            "--title T --message M --enabled true --trigger {} --time-zone UTC --agent 2 --target NEW_SESSION --environment 3 --workspace-mode EXISTING --cwd /work --parent 4 --key "
                + KEY),
        call(
            "schedule.modify",
            "1 --expect-version 0 --title T --message M --trigger {} --time-zone UTC --agent 2 --target NEW_SESSION --environment 3 --workspace-mode EXISTING --cwd /work --parent 4"),
        call("schedule.modify", "1 --expect-version 0 --target BRANCH --thread 2"));
  }

  @Test
  void controlSendCannotAlsoSelectModel() {
    var valid = call("thread.send", "1 --control 2 --message M --key " + KEY);
    ControlProtocolCodec.encodeBinary(envelope(valid, 1));
    var invalid = valid.toBuilder().addArgs("--model").addArgs("model").build();
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolCodec.encodeBinary(envelope(invalid, 1)));
  }

  private static Envelope envelope(ExecutionCall call, int sequence) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.EXECUTION_CALL)
        .setEnvironmentId(ENVIRONMENT_ID.value())
        .setInvocationId(new UUID(0, sequence).toString())
        .setExecutionCall(call)
        .build();
  }

  private static ExecutionCall call(String operation, String operands) {
    return ExecutionCall.newBuilder()
        .setExecution(
            ExecutionIdentity.newBuilder()
                .setExecutionId(9126L)
                .setControlId(9127L)
                .setCwd("/srv/repo"))
        .setOperation(operation)
        .addAllArgs(List.of(operands.split(" ")))
        .build();
  }
}
