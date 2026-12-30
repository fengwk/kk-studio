package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.web.daemon.LocalTurnStartRejectionPostgresIntegrationTest.PeerCompiler;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

@EnabledOnOs(OS.LINUX)
class LocalTurnFixtureTest {
  @Test
  void stopsRemainingDaemonsAfterFailure() throws Exception {
    var failure = new IllegalStateException("worker stop");
    var first = new ProcessBuilder("cat").start();
    try {
      var second = new ProcessBuilder("cat").start();
      try {
        assertSame(
            failure,
            assertThrows(
                IllegalStateException.class,
                () ->
                    LocalTurnProductionChainTest.stopChain(
                        () -> {
                          throw failure;
                        },
                        first,
                        null,
                        second)));
        assertFalse(first.isAlive());
        assertFalse(second.isAlive());
      } finally {
        second.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
      }
    } finally {
      first.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void compilerExitStatusIsPreserved(@TempDir Path dir) throws Exception {
    Path log = dir.resolve("build.log");
    var process =
        PeerCompiler.builder("sh", "-c", "echo stopped; exit 17")
            .directory(dir.toFile())
            .redirectOutput(log.toFile())
            .start();
    var failure =
        assertThrows(AssertionError.class, () -> PeerCompiler.awaitCompilation(process, log, 5));
    assertEquals(17, process.exitValue());
    assertTrue(failure.getMessage().contains("Go interop peer compilation failed: stopped"));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @Timeout(20)
  void compilationCancellationStopsChildAndCompiler(boolean interrupt, @TempDir Path dir)
      throws Exception {
    Path log = dir.resolve("build.log");
    Path gate = dir.resolve("gate");
    assertEquals(0, new ProcessBuilder("mkfifo", gate.toString()).start().waitFor());
    try (var pipe = FileChannel.open(gate, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
      var compiler =
          PeerCompiler.builder(
                  "sh",
                  "-c",
                  """
          exec 3<gate
          echo $$
          head -c 1 <&3 >/dev/null & echo $!
          wait
          cat <&3 & echo $! > successor
          echo ready
          wait
          """)
              .directory(dir.toFile())
              .redirectError(log.toFile())
              .start();
      try {
        var reader = compiler.inputReader();
        var leader = ProcessHandle.of(Long.parseLong(reader.readLine())).orElseThrow();
        long pid = Long.parseLong(reader.readLine());
        var child = ProcessHandle.of(pid).orElseThrow();
        Throwable failure;
        if (interrupt) {
          // Let the first child finish before cancellation to exercise an already running
          // successor.
          pipe.write(ByteBuffer.wrap(new byte[] {1}));
          assertEquals("ready", reader.readLine());
          assertTrue(Files.exists(dir.resolve("successor")));
          Thread.currentThread().interrupt();
          failure =
              assertThrows(
                  InterruptedException.class,
                  () -> PeerCompiler.awaitCompilation(compiler, log, 90));
        } else {
          failure =
              assertThrows(
                  AssertionError.class, () -> PeerCompiler.awaitCompilation(compiler, log, 0));
          assertTrue(failure.getMessage().contains("Go interop peer compilation timed out"));
        }
        assertEquals(0, failure.getSuppressed().length);
        assertFalse(leader.isAlive());
        assertFalse(child.isAlive());
        assertFalse(compiler.isAlive());
        Path successor = dir.resolve("successor");
        if (Files.exists(successor)) {
          long next = Long.parseLong(Files.readString(successor).trim());
          assertFalse(
              ProcessHandle.of(next).map(ProcessHandle::isAlive).orElse(false),
              "successor survived cancellation");
        }
        Files.delete(log);
      } finally {
        compiler.getOutputStream().close();
        if (!compiler.waitFor(5, TimeUnit.SECONDS)) {
          compiler.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
      }
    }
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "KK_LOCALAGENT_PRODUCTION_TEST", matches = "1")
  void bridgeCloseCancelsHeldAnswer(@TempDir Path dir) throws Exception {
    try (var resource =
        getClass()
            .getResourceAsStream(
                "/fun/fengwk/kkstudio/web/harness/local-turn-answer-rejection-bridge.mjs")) {
      Files.copy(resource, dir.resolve("bridge.mjs"));
    }
    Files.writeString(dir.resolve("bridge-production.mjs"), "process.stdin.resume();");
    Files.createFile(dir.resolve("fixture-hold-next-native-answer"));
    var proxy =
        new ProcessBuilder(
                LocalProductionChainSupport.localAgentTestNode().toString(), "bridge.mjs")
            .directory(dir.toFile())
            .inheritIO()
            .redirectInput(ProcessBuilder.Redirect.PIPE)
            .start();
    try {
      try (var writer = proxy.outputWriter()) {
        writer.write("{\"type\":\"answer\",\"requestId\":\"1\"}\n");
      }
      assertTrue(proxy.waitFor(5, TimeUnit.SECONDS), "proxy survived bridge EOF");
      assertEquals(0, proxy.exitValue());
      assertEquals(
          "held:1\n", Files.readString(dir.resolve("fixture-native-answer-control-calls")));
    } finally {
      proxy.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
    }
  }
}
