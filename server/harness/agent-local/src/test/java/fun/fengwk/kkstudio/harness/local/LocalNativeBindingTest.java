package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.LocalRuntimeIds;
import fun.fengwk.kkstudio.harness.local.LocalExecutionStore.Binding;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.spi.driver.DriverStorage;
import fun.fengwk.kkstudio.harness.spi.driver.TurnResolution;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;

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
            null,
            stopped ? ThreadExecutionControl.STOPPED : ThreadExecutionControl.RUNNABLE,
            0,
            1,
            0,
            Instant.EPOCH,
            Instant.EPOCH);
    var run =
        new LocalExecutionStore.Execution(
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
        (LocalExecutionStore)
            Proxy.newProxyInstance(
                LocalExecutionStore.class.getClassLoader(),
                new Class<?>[] {LocalExecutionStore.class},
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
      assertEquals(run.launchEntryId(), live.orElseThrow().turnStartEntryId());
      assertFalse(live.orElseThrow().waiting());
      assertTrue(live.orElseThrow().jobs().isEmpty());
    }
  }

  @Test
  void runInputHeadIgnoresTrailingSettingsBeforeTheRun() {
    var settings =
        new BranchSettings(
            UUID.nameUUIDFromBytes("local".getBytes(StandardCharsets.UTF_8)),
            new ExecutionSelection("local", "{}"));
    var root = new Entry(id(21), id(20), null, new RootPayload(settings), Instant.EPOCH);
    var control =
        new Entry(id(22), id(20), root.id(), new SettingsPayload(settings, id(1)), Instant.EPOCH);
    var start =
        new Entry(
            id(23),
            id(20),
            control.id(),
            new TurnStartPayload(TurnStartReason.INPUT, settings, id(1), null, null),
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
  void platformChangePreventsNativeSessionReuse() {
    Binding previous = binding("append prompt", "reminder");
    Binding next = binding("append prompt", "changed reminder");

    assertFalse(LocalAgentDriver.matches(previous, next));
  }

  @Test
  void validateSettingsAcceptsModelAndEffortOverrides() {
    LocalAgentDriver driver = driver();

    for (String override :
        List.of(
            "{\"model\":\"model\"}",
            "{\"effort\":\"high\"}",
            "{\"model\":\"model\",\"effort\":\"high\"}")) {
      assertDoesNotThrow(() -> driver.validateSettings(override), override);
    }
  }

  @Test
  void validateSettingsRejectsUnknownOrBlankOverrides() {
    LocalAgentDriver driver = driver();

    for (String override :
        List.of("{\"runtime\":\"claude\"}", "{\"model\":\"\"}", "{\"effort\":\"\"}", "{}")) {
      assertThrows(
          IllegalArgumentException.class, () -> driver.validateSettings(override), override);
    }
  }

  @Test
  void rejectsUnsupportedRuntimeOptionsDuringLocalPlanning() {
    UUID session = id(2);
    BranchSettings settings = new BranchSettings(id(5), null);
    TurnIdentity identity =
        new TurnIdentity(
            id(11),
            id(4),
            new UUID(0L, 999L),
            new TurnIdentity.AgentRef(id(5), id(6), "local"),
            new TurnIdentity.Placement(id(8), new UUID(0L, 998L), "/work"),
            List.of(),
            id(3),
            0);
    for (String runtime : LocalRuntimeIds.ALL) {
      String preparation = preparation(id(8), runtime, "", List.of(), "platform text", "");
      LocalAgentDriver driver = driver();
      TurnResolution.Accepted accepted =
          assertInstanceOf(
              TurnResolution.Accepted.class,
              driver.resolveTurn(
                  session,
                  threadFor(id(1), session),
                  path(settings, id(3), id(7), identity),
                  null,
                  preparation));
      assertNotNull(accepted);
    }
    for (String runtime : new String[] {"pi", "dsh", "bottega"}) {
      TurnResolution.Rejected rejected =
          assertInstanceOf(
              TurnResolution.Rejected.class,
              driver()
                  .resolveTurn(
                      session,
                      threadFor(id(1), session),
                      path(settings, id(3), id(7), identity),
                      null,
                      preparation(id(8), runtime, "", List.of("--flag"), "platform text", "")));
      assertEquals("Unsupported Local Agent runtime or options", rejected.error().message());
    }
    TurnResolution.Rejected nativeAgent =
        assertInstanceOf(
            TurnResolution.Rejected.class,
            driver()
                .resolveTurn(
                    session,
                    threadFor(id(1), session),
                    path(settings, id(3), id(7), identity),
                    null,
                    preparation(id(8), "codex", "claude", List.of(), "platform text", "")));
    assertEquals("Unsupported Local Agent runtime or options", nativeAgent.error().message());
  }

  /** Same frozen preparation shape written by TurnPreparation.preparationJson. */
  private static String preparation(
      UUID environment,
      String runtime,
      String nativeAgent,
      List<String> launchArgs,
      String platformPrompt,
      String skillsPrompt) {
    ObjectNode root = HarnessJson.STRICT_DECIMAL.createObjectNode();
    ObjectNode local = root.putObject("local");
    local.put("environmentId", environment.toString());
    ObjectNode settings = local.putObject("settings");
    settings.put("runtime", runtime);
    settings.putNull("model");
    settings.putNull("effort");
    if (nativeAgent == null) {
      settings.putNull("nativeAgent");
    } else {
      settings.put("nativeAgent", nativeAgent);
    }
    settings.set("launchArgs", HarnessJson.STRICT_DECIMAL.valueToTree(launchArgs));
    local.put("runtimeVersion", "1");
    ObjectNode capabilities = local.putObject("runtimeCapabilities");
    capabilities.put("answer", false);
    capabilities.put("compact", true);
    capabilities.put("nativeAgent", false);
    capabilities.put("steer", "supported");
    local.put("platformPrompt", platformPrompt);
    local.put("skillsPrompt", skillsPrompt);
    return root.toString();
  }

  private static ThreadState threadFor(UUID threadId, UUID session) {
    return new ThreadState(
        threadId,
        session,
        null,
        id(7),
        "0".repeat(64),
        "thread",
        threadId,
        null,
        ThreadKind.USER,
        null,
        ThreadExecutionControl.RUNNABLE,
        0,
        1,
        0,
        Instant.EPOCH,
        Instant.EPOCH);
  }

  private static EntryPath path(
      BranchSettings settings, UUID rootId, UUID inputId, TurnIdentity identity) {
    UUID session = id(2);
    return new EntryPath(
        List.of(
            new Entry(rootId, session, null, new RootPayload(settings), Instant.EPOCH),
            new Entry(
                id(12),
                session,
                rootId,
                new TurnStartPayload(TurnStartReason.INPUT, settings, id(1), null, identity),
                Instant.EPOCH),
            new Entry(
                inputId,
                session,
                id(12),
                new MessagePayload(
                    new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hi"))),
                    null,
                    null),
                Instant.EPOCH)));
  }

  @Test
  void compactionRequiresMatchingConfigurationAndHistoryHead() {
    UUID session = id(2);
    UUID rootId = id(3);
    UUID startId = id(10);
    BranchSettings settings = new BranchSettings(id(5), null);
    TurnIdentity.AgentRef agent = new TurnIdentity.AgentRef(id(5), id(6), "local");
    TurnIdentity identity =
        new TurnIdentity(
            id(11),
            id(4),
            new UUID(0L, 999L),
            agent,
            new TurnIdentity.Placement(id(8), new UUID(0L, 998L), "/work"),
            List.of(),
            rootId,
            0);
    String preparation = preparation(id(8), "claude", null, List.of(), "platform text", "");
    String configHash = LocalAgentDriver.configHash(preparation, settings.execution());
    Binding previous =
        new Binding(
            id(1),
            session,
            id(4),
            id(5),
            id(8),
            "/work",
            preparation,
            configHash,
            rootId,
            "native-session");
    var root = new Entry(rootId, session, null, new RootPayload(settings), Instant.EPOCH);
    var start =
        new Entry(
            startId,
            session,
            rootId,
            new TurnStartPayload(
                TurnStartReason.COMPACTION,
                settings,
                id(1),
                CompactionStart.pending(CompactionTrigger.THRESHOLD, rootId),
                identity),
            Instant.EPOCH);
    ThreadState thread =
        new ThreadState(
            id(1),
            session,
            null,
            startId,
            "0".repeat(64),
            "thread",
            id(1),
            null,
            ThreadKind.USER,
            null,
            ThreadExecutionControl.RUNNABLE,
            0,
            1,
            0,
            Instant.EPOCH,
            Instant.EPOCH);
    LocalAgentDriver driver = driver();
    DriverStorage storage = storage(previous);

    TurnResolution.Accepted accepted =
        assertInstanceOf(
            TurnResolution.Accepted.class,
            driver.resolveTurn(
                session, thread, new EntryPath(List.of(root, start)), null, preparation, storage));
    assertNull(accepted.systemChange());

    String changedPreparation = preparation.replace("platform text", "changed platform text");
    TurnResolution rejectedConfig =
        driver.resolveTurn(
            session,
            thread,
            new EntryPath(List.of(root, start)),
            null,
            changedPreparation,
            storage);
    TurnResolution.Rejected configError =
        assertInstanceOf(TurnResolution.Rejected.class, rejectedConfig);
    assertEquals("Local compaction configuration changed.", configError.error().message());

    Binding staleHead =
        new Binding(
            id(1),
            session,
            id(4),
            id(5),
            id(8),
            "/work",
            preparation,
            configHash,
            id(99),
            "native-session");
    TurnResolution rejectedHead =
        driver.resolveTurn(
            session,
            thread,
            new EntryPath(List.of(root, start)),
            null,
            preparation,
            storage(staleHead));
    TurnResolution.Rejected headError =
        assertInstanceOf(TurnResolution.Rejected.class, rejectedHead);
    assertEquals(
        "Local compaction requires a supported, reusable native session.",
        headError.error().message());
  }

  private static DriverStorage storage(Binding binding) {
    return new DriverStorage() {
      @Override
      public <T> T privateStorage(Class<T> type) {
        return type.cast(
            Proxy.newProxyInstance(
                LocalExecutionStore.class.getClassLoader(),
                new Class<?>[] {LocalExecutionStore.class},
                (proxy, method, args) -> {
                  if (method.getName().equals("binding")) {
                    return Optional.of(binding);
                  }
                  throw new AssertionError(method.getName());
                }));
      }
    };
  }

  private static Binding binding(String appendPrompt, String reminder) {
    UUID threadId = id(1);
    UUID head = id(3);
    var agent = new TurnIdentity.AgentRef(id(5), id(6), "local");
    var identity =
        new TurnIdentity(
            id(7),
            id(4),
            new UUID(0L, 999L),
            agent,
            new TurnIdentity.Placement(id(8), new UUID(0L, 998L), "/work"),
            List.of(),
            head,
            0);
    String preparation = preparation(id(8), "claude", null, List.of(), reminder, appendPrompt);
    return new Binding(
        threadId,
        id(2),
        identity.actorId(),
        agent.agentId(),
        identity.placement().environmentId(),
        identity.placement().cwd(),
        preparation,
        appendPrompt + ":" + reminder,
        head,
        "native-session");
  }

  private static LocalAgentDriver driver() {
    HarnessStore store =
        (HarnessStore)
            Proxy.newProxyInstance(
                HarnessStore.class.getClassLoader(),
                new Class<?>[] {HarnessStore.class},
                (proxy, method, args) -> null);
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
    ScheduledExecutorService scheduler =
        (ScheduledExecutorService)
            Proxy.newProxyInstance(
                ScheduledExecutorService.class.getClassLoader(),
                new Class<?>[] {ScheduledExecutorService.class},
                (proxy, method, args) -> null);
    return new LocalAgentDriver(
        new LocalTurnWorker(
            store,
            gateway,
            journal,
            () -> new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(10)),
            scheduler,
            Runnable::run));
  }

  @Test
  void sessionReuseRequiresEveryBindingDimension() {
    Binding previous = binding(-1);
    assertTrue(LocalAgentDriver.matches(previous, binding(-1)));
    for (int dimension = 0; dimension < 8; dimension++) {
      assertFalse(LocalAgentDriver.matches(previous, binding(dimension)), "dimension " + dimension);
    }
  }

  private static Binding binding(int changedDimension) {
    return new Binding(
        id(changedDimension == 0 ? 2 : 1),
        id(changedDimension == 1 ? 2 : 1),
        id(changedDimension == 2 ? 2 : 1),
        id(changedDimension == 3 ? 2 : 1),
        id(changedDimension == 4 ? 2 : 1),
        changedDimension == 5 ? "/other" : "/work",
        localPreparation("claude"),
        changedDimension == 6 ? "other-config-hash" : "config-hash",
        id(changedDimension == 7 ? 2 : 1),
        "native-session");
  }

  @Test
  void bindingRuntimeDerivesFromPreparationAndDifferentRuntimeCannotResume() {
    String claude = localPreparation("claude");
    String pi = localPreparation("pi");
    String claudeHash = LocalAgentDriver.configHash(claude, null);
    String piHash = LocalAgentDriver.configHash(pi, null);
    assertNotEquals(claudeHash, piHash);
    Binding previous = bindingWith("claude");
    Binding next = bindingWith("pi");

    assertEquals("claude", previous.runtime());
    assertEquals("pi", next.runtime());
    assertEquals(next.runtime(), next.evidence().runtime());
    assertFalse(LocalAgentDriver.matches(previous, next));
  }

  private static Binding bindingWith(String runtime) {
    String preparation = localPreparation(runtime);
    return new Binding(
        id(1),
        id(2),
        id(4),
        id(5),
        id(8),
        "/work",
        preparation,
        LocalAgentDriver.configHash(preparation, null),
        id(3),
        "native-session");
  }

  private static String localPreparation(String runtime) {
    return preparation(id(8), runtime, null, List.of(), "platform", "");
  }

  private static UUID id(long value) {
    return new UUID(0, value);
  }
}
