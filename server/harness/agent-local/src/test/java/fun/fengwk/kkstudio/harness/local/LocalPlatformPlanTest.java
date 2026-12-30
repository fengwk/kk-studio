package fun.fengwk.kkstudio.harness.local;

import static fun.fengwk.kkstudio.harness.local.TestIds.id;
import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCommit;
import fun.fengwk.kkstudio.harness.spi.driver.DriverStorage;
import fun.fengwk.kkstudio.harness.spi.driver.TurnResolution;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

class LocalPlatformPlanTest {
  @ParameterizedTest
  @CsvSource({"claude,false", "pi,false", "codebuddy,true", "devin,true"})
  void freezesPlatformAsSystemWithoutModifyingUserInput(String runtime, boolean prefix) {
    Long session = id(1001);
    AtomicLong allocatedIds = new AtomicLong(2000);
    Long threadId = id(1002);
    Long environment = id(1003);
    var settings =
        new BranchSettings(
            id(161),
            new ExecutionSelection("local", "{\"runtime\":\"" + runtime + "\",\"launchArgs\":[]}"));
    var preparation = HarnessJson.STRICT_DECIMAL.createObjectNode();
    var local = preparation.putObject("local");
    local.put("environmentId", environment.toString());
    local.put("runtimeVersion", "1");
    local.put("platformPrompt", "platform text");
    local.put("skillsPrompt", prefix ? "" : "skills text");
    local
        .putObject("runtimeCapabilities")
        .put("answer", false)
        .put("compact", false)
        .put("nativeAgent", false)
        .put("steer", false);
    local
        .putObject("settings")
        .put("runtime", runtime)
        .putNull("model")
        .putNull("effort")
        .putNull("nativeAgent");
    local
        .withObjectProperty("settings")
        .set("launchArgs", HarnessJson.STRICT_DECIMAL.createArrayNode());
    String preparationJson = HarnessJson.STRICT_DECIMAL.writeValueAsString(preparation);
    var identity =
        new TurnIdentity(
            id(1004),
            id(1005),
            id(999),
            new TurnIdentity.AgentRef(settings.agentId(), id(1006), "local"),
            new TurnIdentity.Placement(environment, id(998), "/work"),
            List.of(),
            0);
    var root = new Entry(id(1007), session, null, new RootPayload(settings), Instant.EPOCH);
    var start =
        new Entry(
            id(1008),
            session,
            root.id(),
            new TurnStartPayload(TurnStartReason.INPUT, settings, threadId, identity),
            Instant.EPOCH);
    var input =
        new Entry(
            id(1009),
            session,
            start.id(),
            new MessagePayload(AgentMessage.user("original input"), null, null),
            Instant.EPOCH);
    var thread =
        new ThreadState(
            threadId,
            session,
            null,
            input.id(),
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
    var gateway = proxy(LocalTurnGateway.class);
    var driver =
        new LocalAgentDriver(
            new LocalTurnWorker(
                proxy(HarnessStore.class),
                gateway,
                proxy(LocalTurnWorker.Journal.class),
                () -> new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(10)),
                proxy(ScheduledExecutorService.class),
                Runnable::run));
    var accepted =
        (TurnResolution.Accepted)
            driver.resolveTurn(
                session, thread, new EntryPath(List.of(root, start, input)), preparationJson);
    assertTrue(accepted.systemChange().baseline());
    assertEquals("platform text", accepted.systemChange().sections().get("platform"));
    assertEquals(!prefix, accepted.systemChange().sections().containsKey("4-skills"));
    assertTrue(accepted.systemChange().addedTools().isEmpty());
    var frozen = new AtomicReference<String>();
    DriverCommit commit =
        (DriverCommit)
            Proxy.newProxyInstance(
                DriverCommit.class.getClassLoader(),
                new Class<?>[] {DriverCommit.class},
                (ignored, method, args) -> {
                  if (method.getName().equals("nextId")) {
                    return allocatedIds.incrementAndGet();
                  }
                  if (method.getName().equals("privateStorage")) {
                    return Proxy.newProxyInstance(
                        LocalExecutionStore.class.getClassLoader(),
                        new Class<?>[] {LocalExecutionStore.class},
                        (p, m, a) -> {
                          if (m.getName().equals("insert")) {
                            frozen.set(((LocalExecutionStore.Execution) a[0]).plan());
                            return null;
                          }
                          if (m.getName().equals("bind")) {
                            return null;
                          }
                          throw new AssertionError(m.getName());
                        });
                  }
                  throw new AssertionError(method.getName());
                });
    accepted.install(commit, threadId, start.id(), input.id());
    var plan = HarnessJson.STRICT_DECIMAL.readTree(frozen.get());
    assertEquals(
        prefix ? "<system-reminder>\nplatform text\n</system-reminder>" : "",
        plan.path("freshSessionPrefix").asString());
    assertEquals(
        prefix ? "" : "platform text\n\nskills text", plan.path("appendSystemPrompt").asString());
    assertEquals("original input", plan.path("inputs").get(0).path("value").asString());
    String configHash = LocalAgentDriver.configHash(preparationJson, settings.execution());
    var binding =
        new LocalExecutionStore.Binding(
            threadId,
            session,
            identity.actorId(),
            identity.agent().agentId(),
            environment,
            "/work",
            preparationJson,
            configHash,
            root.id(),
            "native-session");
    DriverStorage storage =
        new DriverStorage() {
          @Override
          public <T> T privateStorage(Class<T> type) {
            return type.cast(
                Proxy.newProxyInstance(
                    LocalExecutionStore.class.getClassLoader(),
                    new Class<?>[] {LocalExecutionStore.class},
                    (p, m, a) -> {
                      if (m.getName().equals("binding")) {
                        return Optional.of(binding);
                      }
                      throw new AssertionError(m.getName());
                    }));
          }
        };
    var reused =
        (TurnResolution.Accepted)
            driver.resolveTurn(
                session,
                thread,
                new EntryPath(List.of(root, start, input)),
                preparationJson,
                storage);
    assertNull(reused.systemChange());
    reused.install(commit, threadId, start.id(), input.id());
    assertEquals(
        "native-session",
        HarnessJson.STRICT_DECIMAL.readTree(frozen.get()).path("nativeSessionId").asString());
  }

  @Test
  void localDriverPublishesOnlyItsOwnWhitelist() {
    LocalAgentDriver driver = newDriver();
    assertEquals(Set.of("model", "effort"), driver.publicSettingFields());
    var projected =
        VisibleHistory.publicSelection(
            new ExecutionSelection(
                "local", "{\"model\":\"m\",\"effort\":\"high\",\"apiKey\":\"secret\"}"),
            driver.publicSettingFields());
    assertEquals("{\"effort\":\"high\",\"model\":\"m\"}", projected.settingsJson());
  }

  @Test
  void localDriverValidatesItsOwnPrivatePreparationContract() {
    Long session = id(1011);
    Long threadId = id(1012);
    Long environment = id(1013);
    var settings = new BranchSettings(id(1014), new ExecutionSelection("local", "{}"));
    var identity =
        new TurnIdentity(
            id(1015),
            id(1016),
            id(1017),
            new TurnIdentity.AgentRef(settings.agentId(), id(1018), "local"),
            new TurnIdentity.Placement(environment, id(1019), "/work"),
            List.of(),
            0);
    var root = new Entry(id(1020), session, null, new RootPayload(settings), Instant.EPOCH);
    var start =
        new Entry(
            id(1021),
            session,
            root.id(),
            new TurnStartPayload(TurnStartReason.INPUT, settings, threadId, identity),
            Instant.EPOCH);
    var input =
        new Entry(
            id(1022),
            session,
            start.id(),
            new MessagePayload(AgentMessage.user("hi"), null, null),
            Instant.EPOCH);
    var path = new EntryPath(List.of(root, start, input));
    var thread =
        new ThreadState(
            threadId,
            session,
            null,
            input.id(),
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
    LocalAgentDriver driver = newDriver();

    var wrongEnvironment =
        localPreparation(id(1023), "frozen reminder", "{\"runtime\":\"claude\"}");
    assertInstanceOf(
        TurnResolution.Rejected.class, driver.resolveTurn(session, thread, path, wrongEnvironment));
    var blankReminder = localPreparation(environment, " ", "{\"runtime\":\"claude\"}");
    assertInstanceOf(
        TurnResolution.Rejected.class, driver.resolveTurn(session, thread, path, blankReminder));
  }

  private static String localPreparation(Long environment, String reminder, String settingsJson) {
    var root = HarnessJson.STRICT_DECIMAL.createObjectNode();
    var local = root.putObject("local");
    local.put("environmentId", environment.toString());
    local.put("runtimeVersion", "1");
    local.put("platformPrompt", reminder);
    local.put("skillsPrompt", "");
    local.putObject("runtimeCapabilities");
    local.set("settings", HarnessJson.STRICT_DECIMAL.readTree(settingsJson));
    return HarnessJson.STRICT_DECIMAL.writeValueAsString(root);
  }

  private static LocalAgentDriver newDriver() {
    return new LocalAgentDriver(
        new LocalTurnWorker(
            proxy(HarnessStore.class),
            proxy(LocalTurnGateway.class),
            proxy(LocalTurnWorker.Journal.class),
            () -> new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(10)),
            proxy(ScheduledExecutorService.class),
            Runnable::run));
  }

  private static <T> T proxy(Class<T> type) {
    return type.cast(
        Proxy.newProxyInstance(
            type.getClassLoader(),
            new Class<?>[] {type},
            (p, m, a) -> {
              throw new AssertionError(m.getName());
            }));
  }
}
