package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.LocalRuntimeIds;
import fun.fengwk.kkstudio.harness.local.LocalTurnStore.Binding;
import fun.fengwk.kkstudio.harness.spi.driver.DriverStorage;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

class LocalNativeBindingTest {

  @ParameterizedTest
  @CsvSource({
    "false,false,false,false",
    "true,false,false,true",
    "true,true,false,false",
    "true,false,true,false"
  })
  void liveExecutionTracksOpenRunsAndStop(
      boolean hasRun, boolean stopped, boolean stopMarker, boolean expected) {
    UUID threadId = id(41);
    var thread =
        new ThreadState(
            threadId,
            id(42),
            null,
            id(43),
            "a".repeat(64),
            "local",
            threadId,
            null,
            ThreadKind.USER,
            ThreadConstraints.NONE,
            stopped ? ThreadExecutionControl.STOPPED : ThreadExecutionControl.RUNNABLE,
            0,
            1,
            0,
            Instant.EPOCH,
            Instant.EPOCH);
    var run =
        new LocalTurnStore.Turn(
            id(44),
            id(42),
            threadId,
            id(45),
            id(46),
            "{}",
            "{\"stop\":" + stopMarker + "}",
            null,
            null,
            false,
            null,
            0,
            null,
            null,
            null,
            null);
    var turns =
        (LocalTurnStore)
            Proxy.newProxyInstance(
                LocalTurnStore.class.getClassLoader(),
                new Class<?>[] {LocalTurnStore.class},
                (proxy, method, args) -> {
                  if (method.getName().equals("openTurns")) {
                    assertEquals(threadId, args[0]);
                    return hasRun ? List.of(run) : List.of();
                  }
                  throw new AssertionError(method.getName());
                });
    var storage =
        new DriverStorage() {
          @Override
          public <T> T privateStorage(Class<T> type) {
            return type.cast(turns);
          }
        };
    var live = driver().liveExecution(storage, thread);
    assertEquals(expected, live.isPresent());
    if (expected) {
      assertEquals(run.id(), live.orElseThrow().executionId());
      assertEquals(run.startEntryId(), live.orElseThrow().turnStartEntryId());
      assertFalse(live.orElseThrow().waiting());
      assertTrue(live.orElseThrow().jobs().isEmpty());
    }
  }

  @Test
  void runInputHeadIgnoresTrailingSettingsBeforeTheRun() {
    var settings = new BranchSettings("local", new ExecutionSelection("local", "{}"));
    var root = new Entry(id(21), id(20), null, new RootPayload(settings), Instant.EPOCH);
    var control =
        new Entry(id(22), id(20), root.id(), new SettingsPayload(settings, id(1)), Instant.EPOCH);
    var start =
        new Entry(
            id(23),
            id(20),
            control.id(),
            new TurnStartPayload(
                TurnStartReason.INPUT, settings, id(1), null, null, null, null, null, null),
            Instant.EPOCH);
    assertEquals(
        root.id(),
        LocalAgentDriver.runInputHead(new EntryPath(List.of(root, control, start)), start.id()));
  }

  @Test
  void bindingFingerprintAllowsReuseForSameAppendPrompt() {
    Binding previous = binding("append prompt", "reminder");
    Binding next = binding("append prompt", "reminder");

    assertTrue(LocalAgentDriver.matches(previous, next));
  }

  @Test
  void bindingFingerprintPreventsReuseWhenAppendPromptChanges() {
    Binding previous = binding("append prompt", "reminder");
    Binding next = binding("changed append prompt", "reminder");

    assertFalse(LocalAgentDriver.matches(previous, next));
  }

  @Test
  void reminderChangeDoesNotPreventNativeSessionReuse() {
    Binding previous = binding("append prompt", "reminder");
    Binding next = binding("append prompt", "changed reminder");

    assertTrue(LocalAgentDriver.matches(previous, next));
    assertFalse(previous.contextHash().equals(next.contextHash()));
  }

  @Test
  void validateSettingsAcceptsEverySupportedRuntime() {
    LocalAgentDriver driver = driver();

    for (String runtime : LocalRuntimeIds.ALL) {
      assertDoesNotThrow(() -> driver.validateSettings(settings(runtime, "", "")), runtime);
    }
  }

  @Test
  void validateSettingsRejectsUnsupportedRuntimeOptions() {
    LocalAgentDriver driver = driver();

    for (String runtime : new String[] {"pi", "dsh", "bottega"}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> driver.validateSettings(settings(runtime, "", "--flag")),
          runtime);
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> driver.validateSettings(settings("codex", "claude-code", "")));
  }

  private static Binding binding(String appendPrompt, String reminder) {
    UUID threadId = id(1);
    UUID head = id(3);
    ThreadState thread =
        new ThreadState(
            threadId,
            id(2),
            null,
            head,
            "0".repeat(64),
            "thread",
            threadId,
            null,
            ThreadKind.USER,
            ThreadConstraints.NONE,
            ThreadExecutionControl.RUNNABLE,
            0,
            1,
            0,
            Instant.EPOCH,
            Instant.EPOCH);
    var execution =
        new ExecutionSelection(
            "local",
            "{\"runtime\":\"claude\",\"model\":\"\",\"effort\":\"\","
                + "\"nativeAgent\":\"\",\"launchArgs\":[]}");
    var agent =
        new TurnIdentity.AgentSnapshot(
            id(5),
            id(6),
            "v1",
            "local",
            new BranchSettings("local", execution),
            "{\"localRuntimeVersion\":\"1\",\"localAppendSystemPrompt\":\""
                + appendPrompt
                + "\",\"localSystemReminder\":\""
                + reminder
                + "\"}");
    var identity =
        new TurnIdentity(
            id(7), id(4), agent, new TurnIdentity.Placement(id(8), "/work"), "test", head, 0);

    return LocalAgentDriver.binding(thread, identity, head, "native-session");
  }

  private static LocalAgentDriver driver() {
    LocalTurnGateway gateway =
        (LocalTurnGateway)
            Proxy.newProxyInstance(
                LocalTurnGateway.class.getClassLoader(),
                new Class<?>[] {LocalTurnGateway.class},
                (proxy, method, args) -> null);
    LocalTurnWorker.Journal journal =
        (LocalTurnWorker.Journal)
            Proxy.newProxyInstance(
                LocalTurnWorker.Journal.class.getClassLoader(),
                new Class<?>[] {LocalTurnWorker.Journal.class},
                (proxy, method, args) -> null);
    return new LocalAgentDriver(new LocalTurnWorker(gateway, journal));
  }

  private static String settings(String runtime, String nativeAgent, String launchArg) {
    String launchArgs = launchArg.isEmpty() ? "[]" : "[\"" + launchArg + "\"]";
    return "{\"runtime\":\""
        + runtime
        + "\",\"nativeAgent\":\""
        + nativeAgent
        + "\",\"launchArgs\":"
        + launchArgs
        + "}";
  }

  @Test
  void sessionReuseRequiresEveryBindingDimensionButIgnoresContextHash() {
    Binding previous = binding(-1, "context-a");

    assertTrue(LocalAgentDriver.matches(previous, binding(-1, "context-a")));
    // Context changes require reinjection, not a new native session.
    assertTrue(LocalAgentDriver.matches(previous, binding(-1, "context-b")));
    for (int dimension = 0; dimension < 9; dimension++) {
      assertFalse(LocalAgentDriver.matches(previous, binding(dimension, "context-a")));
    }
  }

  private static Binding binding(int changedDimension, String contextHash) {
    return new Binding(
        id(changedDimension == 0 ? 2 : 1),
        id(changedDimension == 8 ? 11 : 10),
        id(changedDimension == 1 ? 2 : 1),
        id(changedDimension == 2 ? 2 : 1),
        id(changedDimension == 3 ? 2 : 1),
        changedDimension == 4 ? "/other" : "/work",
        changedDimension == 5 ? "other-runtime" : "runtime",
        changedDimension == 6 ? "other-fingerprint" : "fingerprint",
        id(changedDimension == 7 ? 2 : 1),
        "native-session",
        contextHash);
  }

  private static UUID id(long value) {
    return new UUID(0, value);
  }
}
