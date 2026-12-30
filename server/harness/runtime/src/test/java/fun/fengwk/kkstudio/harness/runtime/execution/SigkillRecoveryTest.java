package fun.fengwk.kkstudio.harness.runtime.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionIdentity;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;

import java.io.BufferedReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 独立子进程写入 PREPARED 后被 SIGKILL，新实例使用同一目录恢复旧 owner 的本地执行。 */
class SigkillRecoveryTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC);

  @TempDir Path directory;

  @Test
  void sigkillReleasesDirectoryLockAndRecoversOwnerExited() throws Exception {
    Assumptions.assumeFalse(
        System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win"),
        "SIGKILL semantics are POSIX-only");

    InMemoryHarnessStore store = new InMemoryHarnessStore();
    store.setClock(CLOCK);
    HarnessRuntimeTestSupport.Baseline baseline = HarnessRuntimeTestSupport.seedBaseline(store);
    Long executionId = TestIds.id(25001L);
    Long invocationId = TestIds.id(25002L);
    UUID ownerLeaseToken = UUID.randomUUID();
    ExecutionIdentity identity =
        ExecutionExitFixtures.localIdentity(
            executionId,
            baseline.threadId(),
            invocationId,
            1,
            ownerLeaseToken,
            ExecutionExitKind.TOOL);
    register(store, identity);

    ProcessBuilder builder = childBuilder(SigkillPreparedFixture.class);
    builder
        .command()
        .addAll(
            List.of(
                directory.toAbsolutePath().toString(),
                identity.executionId().toString(),
                identity.threadId().toString(),
                identity.invocationId().toString(),
                identity.ownerLeaseToken().toString()));
    awaitPreparedAndKill(builder.start(), 10);

    try (ExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      ExecutionExitConfirmer confirmer =
          new ExecutionExitConfirmer(
              store,
              journal,
              CLOCK,
              () ->
                  new DriverRegistry(new FakeAgentDriver("fake"), new FakeAgentDriver("builtin")));
      confirmer.recoverPreviousRun();

      ExecutionExitFact recovered =
          store.transaction(tx -> tx.exits().find(executionId)).orElseThrow();
      assertEquals(ExecutionExitState.OWNER_EXITED, recovered.state());
      ExecutionExitJournalSnapshot snapshot = journal.loadAll();
      assertTrue(snapshot.records().isEmpty(), "confirmed recovery must clean the journal record");
    }
  }

  @Test
  void silentChildTimesOutAndIsReaped() throws Exception {
    Process child = childBuilder(SilentChild.class).start();
    TimeoutException timeout =
        assertThrows(TimeoutException.class, () -> awaitPreparedAndKill(child, 1));
    assertEquals(0, timeout.getSuppressed().length);
    assertFalse(child.isAlive());
  }

  public static final class SilentChild {
    public static void main(String[] args) throws Exception {
      System.in.read();
    }
  }

  private static void awaitPreparedAndKill(Process child, int timeoutSeconds) throws Exception {
    try (AutoCloseable cleanup =
        () -> {
          child.destroyForcibly();
          assertTrue(child.waitFor(10, TimeUnit.SECONDS), "SIGKILLed child must terminate");
        }) {
      FutureTask<String> marker =
          new FutureTask<>(
              () -> {
                try (BufferedReader output = child.inputReader(StandardCharsets.UTF_8)) {
                  return output.readLine();
                }
              });
      Thread.startVirtualThread(marker);
      assertEquals(
          "PREPARED",
          marker.get(timeoutSeconds, TimeUnit.SECONDS),
          "child must persist PREPARED before the kill");
    }
  }

  private static ProcessBuilder childBuilder(Class<?> fixture) {
    String java =
        Path.of(System.getProperty("java.home"), "bin", "java").toAbsolutePath().toString();
    String classpath =
        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path", ""));
    return new ProcessBuilder(java, "-cp", classpath, fixture.getName())
        .redirectError(ProcessBuilder.Redirect.INHERIT);
  }

  private static void register(InMemoryHarnessStore store, ExecutionIdentity identity) {
    store.transaction(
        tx -> {
          tx.threads().lock(identity.threadId());
          return tx.exits()
              .register(
                  ExecutionExitFixtures.fact(
                      identity.executionId(),
                      identity.threadId(),
                      identity.invocationId(),
                      identity.attempt(),
                      identity.ownerLeaseToken(),
                      identity.kind(),
                      null,
                      null,
                      ExecutionExitState.UNCONFIRMED,
                      CLOCK.instant(),
                      null,
                      null));
        });
  }
}
