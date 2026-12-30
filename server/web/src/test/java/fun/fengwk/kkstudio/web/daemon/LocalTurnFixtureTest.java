package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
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
