package fun.fengwk.kkstudio.platform.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.AgentSnapshot;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.Placement;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTerminationCause;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.LiveEnvironmentStatus;
import fun.fengwk.kkstudio.platform.harness.local.LocalTurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.credential.PluginCredentialStore;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Exercises host evidence through the production TurnPreparation boundary. */
class BuiltinHostPreparationTest {

  private static final UUID ENVIRONMENT_UUID =
      UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final EnvironmentId ENVIRONMENT_ID = EnvironmentId.of(ENVIRONMENT_UUID);
  private static final UUID SPACE_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
  private static final String AUTHORIZATION = "{\"spaceId\":\"" + SPACE_ID + "\"}";
  private static final String CWD = "/work/project";
  private static final String BUILTIN_AGENTS_MD_PATH = "/work/shared/AGENTS.md";
  private static final String RESPONSE =
      "{\"skills\":[{\"name\":\"review\",\"description\":\"Review code\","
          + "\"path\":\"/work/skills/review/SKILL.md\"}],\"rules\":[{"
          + "\"path\":\"/work/project/AGENTS.md\",\"content\":\"Use concise diffs\"}],"
          + "\"missingSkillNames\":[\"not-installed\"]}";

  @AfterEach
  void clearTransactionFlag() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  @Test
  void preparesAndFreezesHostContextAndSendsExactArguments() throws Exception {
    CapturingTransport transport =
        new CapturingTransport(
            (id, request, listener) -> {
              assertEquals(ENVIRONMENT_ID, id);
              assertEquals(EnvironmentCapabilityIds.AGENT_CONTEXT, request.descriptor().id());
              listener.onComplete(
                  new EnvironmentCapabilityResult(request.call().id(), List.of(), false, RESPONSE));
              return new FakeHandle();
            });
    Fixture fixture = fixture(transport, true, true);

    TurnPreparation.Selection selection =
        fixture.select(agent("[]"), placement(), TurnPreparation.Purpose.MESSAGE);
    TurnPreparation.Prepared prepared = fixture.preparation().prepare(selection);
    AgentSnapshot frozen = fixture.freeze(prepared, selection);

    assertEquals(1, transport.invocations);
    JsonNode arguments = HarnessJson.STRICT.readTree(transport.request.call().argumentsJson());
    assertEquals(CWD, arguments.path("cwd").asText());
    assertEquals("[\"review\",\"not-installed\"]", arguments.path("skillNames").toString());
    assertEquals(BUILTIN_AGENTS_MD_PATH, arguments.path("builtinAgentsMdPath").asText());

    TurnPreparation.FrozenBuiltin result =
        TurnPreparation.builtinContext(HarnessJson.STRICT.readTree(frozen.effectiveParameters()));
    assertNotNull(result);
    assertEquals(
        List.of("review"),
        result.hostContext().skills().stream().map(HostAgentContext.Skill::name).toList());
    assertEquals("/work/skills/review/SKILL.md", result.hostContext().skills().getFirst().path());
    assertEquals("Use concise diffs", result.hostContext().rules().getFirst().content());
    assertEquals(List.of("not-installed"), result.hostContext().missingSkillNames());
    assertTrue(
        result.hostContext().skills().stream()
            .noneMatch(skill -> skill.name().equals("not-installed")));
    assertEquals("x86_64", result.collaboration().architecture());
    assertEquals("Work environment", result.collaboration().environment().environmentName());
  }

  @Test
  void offlineEnvironmentProducesAnExplicitUnavailableProblem() {
    CapturingTransport transport =
        new CapturingTransport(
            (id, request, listener) -> {
              throw new EnvironmentCapabilityUnavailableException("offline");
            });
    Fixture fixture = fixture(transport, false, false);
    var selection = fixture.select(agent("[]"), placement(), TurnPreparation.Purpose.MESSAGE);

    DomainException failure =
        assertThrows(DomainException.class, () -> fixture.preparation().prepare(selection));

    assertEquals(DomainErrorCode.UNAVAILABLE, failure.code());
    assertEquals("AGENT_CONTEXT_UNAVAILABLE", failure.reason());
    assertEquals(1, transport.invocations);
  }

  // A connected host that never delivers a terminal must be cancelled, not frozen as empty.
  @Test
  @Timeout(25)
  void timesOutAndTerminatesTheOutstandingInvocation() {
    var handle = mock(EnvironmentCapabilityExecutionHandle.class);
    var transport = new CapturingTransport((id, request, listener) -> handle);
    var fixture = fixture(transport, false, true);
    var selection = fixture.select(agent("[]"), placement(), TurnPreparation.Purpose.MESSAGE);

    var error = assertThrows(DomainException.class, () -> fixture.preparation().prepare(selection));

    assertEquals("AGENT_CONTEXT_UNAVAILABLE", error.reason());
    assertEquals("Timed out reading Agent context", error.getMessage());
    verify(handle).terminate(EnvironmentCapabilityTerminationCause.TIMED_OUT);
    assertEquals(1, transport.invocations);
  }

  @Test
  void noSelectedEnvironmentSkipsHostCapability() {
    CapturingTransport transport =
        new CapturingTransport(
            (id, request, listener) -> {
              throw new AssertionError(
                  "host capability must not be invoked without an Environment");
            });
    Fixture fixture = fixture(transport, false, true);
    AgentSnapshot original = agent("[]");
    var selection = fixture.select(original, null, TurnPreparation.Purpose.MESSAGE);

    var prepared = fixture.preparation().prepare(selection);
    AgentSnapshot frozen = fixture.freeze(prepared, selection);

    assertEquals(0, transport.invocations);
    assertEquals(original, frozen);
    verifyNoInteractions(fixture.environmentRepository(), fixture.environmentRegistry());
  }

  @Test
  void compactionSkipsBuiltinHostPreparationEvenWithPlacement() {
    CapturingTransport transport =
        new CapturingTransport(
            (id, request, listener) -> {
              throw new AssertionError("Builtin compaction must not read host context");
            });
    Fixture fixture = fixture(transport, true, true);
    AgentSnapshot original = agent("[\"shell\"]");
    var selection = fixture.select(original, placement(), TurnPreparation.Purpose.COMPACTION);

    TurnPreparation.Prepared prepared = fixture.preparation().prepare(selection);
    AgentSnapshot frozen = fixture.freeze(prepared, selection);

    assertEquals(0, transport.invocations);
    assertEquals(original, frozen);
  }

  @Test
  void changedEnvironmentVersionCannotReuseTheOldHostRead() {
    // Model the two committed reads around a successful Daemon response.
    var transport =
        new CapturingTransport(
            (id, request, listener) -> {
              listener.onComplete(
                  new EnvironmentCapabilityResult(
                      request.call().id(),
                      List.of(),
                      false,
                      "{\"skills\":[],\"rules\":[],\"missingSkillNames\":[]}"));
              return new FakeHandle();
            });
    var fixture = fixture(transport, true, true);
    var original = agent("[]");
    var selected = fixture.select(original, placement(), TurnPreparation.Purpose.MESSAGE);
    var prepared = fixture.preparation().prepare(selected);
    fixture.environmentRepository().getById(ENVIRONMENT_UUID).setVersion(4L);
    var current = fixture.select(original, placement(), TurnPreparation.Purpose.MESSAGE);
    var failure = assertThrows(DomainException.class, () -> fixture.freeze(prepared, current));
    assertEquals("TURN_SELECTION_CHANGED", failure.reason());
    assertEquals(1, transport.invocations);
  }

  private static Fixture fixture(
      CapturingTransport transport, boolean withAgentsPath, boolean online) {
    EnvironmentRepository environments = mock(EnvironmentRepository.class);
    EnvironmentRegistry connections = mock(EnvironmentRegistry.class);
    Environment environment = new Environment();
    environment.setId(ENVIRONMENT_UUID);
    environment.setName("Work environment");
    environment.setNote("A test environment");
    environment.setVersion(3L);
    if (withAgentsPath) {
      DaemonConfigDTO daemonConfig = new DaemonConfigDTO();
      daemonConfig.setBuiltinAgentsMdPath(BUILTIN_AGENTS_MD_PATH);
      environment.setDaemonConfig(daemonConfig);
    }
    when(environments.getById(ENVIRONMENT_UUID)).thenReturn(environment);
    DaemonHostInfo host =
        new DaemonHostInfo(
            DaemonOperatingSystem.LINUX, "UTC", "developer", "/srv/fixture-home", "/tmp", "x86_64");
    EnvironmentConnection connection =
        new EnvironmentConnection(
            ENVIRONMENT_ID,
            UUID.randomUUID(),
            UUID.randomUUID(),
            LiveEnvironmentStatus.READY,
            new DaemonReadyMetadata("1.0.0", host),
            List.of(),
            Instant.now(),
            Instant.now().plusSeconds(60));
    when(connections.find(ENVIRONMENT_ID))
        .thenReturn(online ? Optional.of(connection) : Optional.empty());
    var spaces = mock(ChatSpaceRelations.class);
    when(spaces.title(SPACE_ID)).thenReturn(Optional.of("Shared space"));
    BuiltinHostPreparation builtin = new BuiltinHostPreparation(transport);
    return new Fixture(
        new TurnPreparation(
            spaces,
            environments,
            connections,
            builtin,
            mock(LocalTurnPreparation.class),
            mock(PluginCatalogRuntime.class),
            new PluginRegistry(List.of()),
            mock(PluginConfigurationRepository.class),
            mock(PluginCredentialStore.class)),
        environments,
        connections);
  }

  private static AgentSnapshot agent(String tools) {
    return new AgentSnapshot(
        UUID.randomUUID(),
        UUID.randomUUID(),
        "v1",
        "builtin",
        new BranchSettings("assistant", new ExecutionSelection("builtin", "{}")),
        "{\"agent\":{\"skills\":[\"review\",\"not-installed\"],\"tools\":" + tools + "}}");
  }

  private static Placement placement() {
    return new Placement(ENVIRONMENT_UUID, CWD);
  }

  private record Fixture(
      TurnPreparation preparation,
      EnvironmentRepository environmentRepository,
      EnvironmentRegistry environmentRegistry) {

    private TurnPreparation.Selection select(
        AgentSnapshot agent, Placement placement, TurnPreparation.Purpose purpose) {
      TransactionSynchronizationManager.setActualTransactionActive(true);
      try {
        return preparation.select(
            purpose,
            agent.ownerId(),
            new TurnPreparation.Target(SPACE_ID, ENVIRONMENT_UUID),
            AUTHORIZATION,
            placement,
            agent);
      } finally {
        TransactionSynchronizationManager.setActualTransactionActive(false);
      }
    }

    private AgentSnapshot freeze(
        TurnPreparation.Prepared prepared, TurnPreparation.Selection selection) {
      TransactionSynchronizationManager.setActualTransactionActive(true);
      try {
        return preparation.freeze(prepared, selection);
      } finally {
        TransactionSynchronizationManager.setActualTransactionActive(false);
      }
    }
  }

  @FunctionalInterface
  private interface Invoker {
    EnvironmentCapabilityExecutionHandle invoke(
        EnvironmentId environmentId,
        EnvironmentCapabilityExecutionRequest request,
        EnvironmentCapabilityExecutionListener listener);
  }

  private static final class CapturingTransport implements EnvironmentCapabilityTransport {
    private final Invoker invoker;
    private int invocations;
    private EnvironmentCapabilityExecutionRequest request;

    private CapturingTransport(Invoker invoker) {
      this.invoker = invoker;
    }

    @Override
    public EnvironmentCapabilityExecutionHandle invoke(
        EnvironmentId environmentId,
        EnvironmentCapabilityExecutionRequest request,
        EnvironmentCapabilityExecutionListener listener) {
      invocations++;
      this.request = request;
      return invoker.invoke(environmentId, request, listener);
    }

    @Override
    public EnvironmentCapabilityExecutionHandle attach(
        EnvironmentId environmentId,
        UUID invocationId,
        EnvironmentCapabilityExecutionListener listener) {
      throw new UnsupportedOperationException();
    }
  }

  private static final class FakeHandle implements EnvironmentCapabilityExecutionHandle {
    @Override
    public void cancel() {}

    @Override
    public boolean isCancelled() {
      return false;
    }

    @Override
    public void terminate(EnvironmentCapabilityTerminationCause cause) {}

    @Override
    public Duration terminalDeliveryGrace() {
      return Duration.ZERO;
    }
  }
}
