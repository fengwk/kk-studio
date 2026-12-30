package fun.fengwk.kkstudio.platform.harness.task;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity.Placement;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.config.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonMcpServerConfiguration;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.RuntimeProbe;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.LiveEnvironmentStatus;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.local.LocalTurnPreparation;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Focused contract tests for frozen Local collaboration context at the preparation boundary. */
class TurnPreparationTest {

  private static final Long ACTOR = 11184810L;
  private static final Long SPACE = 12303291L;
  private static final Long SESSION = 13421772L;
  private static final Long THREAD = 14540253L;
  private static final Long ENVIRONMENT = 15658734L;

  @AfterEach
  void clearTransactionFlag() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  @Test
  void requireBoundEnvironmentAllowsMatchingLocalAndUnboundBuiltinAgents() {
    TurnPreparation.requireBoundEnvironment(
        localAgent(), new Placement(ENVIRONMENT, Long.valueOf(998L), "/work"));

    AgentRuntime builtin = runtime(nextTestId(), BuiltinExecution.DRIVER, null, null, null, null);
    TurnPreparation.requireBoundEnvironment(builtin, null);
  }

  @Test
  void requireBoundEnvironmentRejectsMissingAndWrongLocalBinding() {
    AgentRuntime missingBinding =
        runtime(nextTestId(), LocalAgentDriver.ID, null, "node", null, null);
    DomainException missing =
        assertThrows(
            DomainException.class,
            () ->
                TurnPreparation.requireBoundEnvironment(
                    missingBinding, new Placement(ENVIRONMENT, Long.valueOf(998L), "/work")));
    assertEquals("LOCAL_ENVIRONMENT_MISMATCH", missing.reason());

    AgentRuntime wrongBinding =
        runtime(nextTestId(), LocalAgentDriver.ID, Long.valueOf(16777215L), "node", null, null);
    DomainException wrong =
        assertThrows(
            DomainException.class,
            () ->
                TurnPreparation.requireBoundEnvironment(
                    wrongBinding, new Placement(ENVIRONMENT, Long.valueOf(998L), "/work")));
    assertEquals("LOCAL_ENVIRONMENT_MISMATCH", wrong.reason());
  }

  @Test
  void localTurnsUseOnlyCliGuidanceAndLeaveSkillsToTheRuntime() {
    var environments = mock(EnvironmentRepository.class);
    var connections = mock(EnvironmentRegistry.class);
    Environment environment = new Environment();
    environment.setId(ENVIRONMENT);
    environment.setName("Work & <env>");
    environment.setNote("Fixture");
    environment.setVersion(7L);
    DaemonConfigDTO config = new DaemonConfigDTO();
    var describedServer = new DaemonMcpServerConfiguration();
    describedServer.setType("stdio");
    describedServer.setCommand("mcp");
    describedServer.setEnabled(true);
    describedServer.setDescription("Alpha <search>, repositories");
    var namesOnlyServer = new DaemonMcpServerConfiguration();
    namesOnlyServer.setType("stdio");
    namesOnlyServer.setCommand("mcp");
    namesOnlyServer.setEnabled(true);
    var disabledServer = new DaemonMcpServerConfiguration();
    disabledServer.setType("stdio");
    disabledServer.setCommand("mcp");
    disabledServer.setEnabled(false);
    disabledServer.setDescription("Do not render");
    config.setMcpServers(
        Map.of("zeta", namesOnlyServer, "alpha", describedServer, "disabled", disabledServer));
    environment.setConfigJson(DaemonConfigCodec.write(config));
    when(environments.getById(ENVIRONMENT)).thenReturn(environment);
    var host =
        new DaemonHostInfo(
            DaemonOperatingSystem.LINUX, "UTC", "developer", "/srv/fixture-home", "/tmp", "x86_64");
    EnvironmentId environmentId = EnvironmentId.of(ENVIRONMENT);
    when(connections.find(environmentId))
        .thenReturn(
            Optional.of(
                new EnvironmentConnection(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    LiveEnvironmentStatus.READY,
                    new DaemonReadyMetadata("1.0.0", host),
                    List.of(),
                    Instant.now(),
                    Instant.now().plusSeconds(60),
                    List.of())));

    var hostQueries = mock(EnvironmentHostQueries.class);
    var stamp =
        new HostStamp(environmentId, UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff"));
    when(hostQueries.ready(environmentId)).thenReturn(Optional.of(stamp));
    var local = new LocalTurnPreparation(hostQueries);
    when(hostQueries.runtime(stamp, "node"))
        .thenReturn(new RuntimeProbe.Available("22.1.0", true, true, true, true, "turn"));
    var shares = mock(AgentShareService.class);
    var preparation =
        new TurnPreparation(spaces(), environments, connections, hostQueries, local, shares);

    TurnPreparation.Selection selection;
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      selection =
          preparation.select(
              TurnPreparation.Purpose.MESSAGE,
              ACTOR,
              new TurnPreparation.Target(SESSION, THREAD),
              SPACE,
              new Placement(ENVIRONMENT, Long.valueOf(998L), "/work/&<project>"),
              localAgent());
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
    TurnPreparation.Prepared prepared = preparation.prepare(selection);
    assertEquals(stamp, prepared.hostStamp());
    String frozen;
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      var otherActor =
          preparation.select(
              selection.purpose(),
              nextTestId(),
              selection.target(),
              selection.spaceId(),
              selection.placement(),
              selection.agent());
      assertEquals(
          "TURN_AUTHORIZATION_CHANGED",
          assertThrows(DomainException.class, () -> preparation.freeze(prepared, otherActor))
              .reason());
      var restricted =
          HarnessJson.STRICT_DECIMAL
              .readTree(preparation.freeze(prepared, selection))
              .at("/local/platformPrompt")
              .asString();
      assertTrue(restricted.startsWith("Treat other Threads"), restricted);
      assertTrue(
          !restricted.contains("kk-cli") && !restricted.contains("KK_CLI_SKILL"), restricted);
      when(shares.effectiveCliPermissions(ACTOR, selection.agent().agentId(), true))
          .thenReturn(List.of("READ"));
      frozen = preparation.freeze(prepared, selection);
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    String parameters = frozen;
    var localNode = HarnessJson.STRICT_DECIMAL.readTree(parameters).required("local");
    assertTrue(parameters.contains("22.1.0"));
    assertTrue(localNode.required("runtimeCapabilities").required("answer").asBoolean());
    assertTrue(localNode.required("runtimeCapabilities").required("approvals").asBoolean());
    String reminder = localNode.required("platformPrompt").asString();
    assertTrue(reminder.contains("<job_result>"), reminder);
    assertTrue(reminder.contains("kk-cli skill list"));
    assertTrue(reminder.contains("$KK_CLI_SKILL"));
    assertTrue(reminder.contains("kk-cli --help"));
    assertTrue(
        reminder.endsWith(
            "<environment os=\"linux\" arch=\"x86_64\" cwd=\"/work/&amp;&lt;project&gt;\"/>"));
    for (String absent :
        List.of(
            "Alpha",
            "zeta",
            "kk-cli plugin list",
            "Work &amp;",
            SESSION.toString(),
            THREAD.toString(),
            ENVIRONMENT.toString(),
            "Agent Loop",
            "host_rules")) {
      assertTrue(!reminder.contains(absent), reminder);
    }
    assertTrue(!localNode.has("skillsPrompt"));

    var compactionSelection =
        new TurnPreparation.Selection(
            TurnPreparation.Purpose.COMPACTION,
            selection.actorId(),
            selection.target(),
            selection.spaceId(),
            selection.placement(),
            selection.agent(),
            selection.spaceTitle(),
            selection.environment());
    TurnPreparation.Prepared compactionPrepared = preparation.prepare(compactionSelection);
    assertEquals(stamp, compactionPrepared.hostStamp());
    verify(hostQueries, times(2)).runtime(stamp, "node");
    verify(hostQueries, times(2)).ready(environmentId);
    verify(hostQueries, times(2)).requireCurrent(stamp);
    verifyNoMoreInteractions(hostQueries);
  }

  private static SpaceRelations spaces() {
    var spaces = mock(SpaceRelations.class);
    when(spaces.title(SPACE)).thenReturn(Optional.of("Shared & <space>"));
    return spaces;
  }

  private static AgentRuntime localAgent() {
    return localAgent("node");
  }

  private static AgentRuntime localAgent(String runtime) {
    return runtime(nextTestId(), LocalAgentDriver.ID, ENVIRONMENT, runtime, "fixture-model", null);
  }

  private static AgentRuntime runtime(
      Long agentId,
      String driver,
      Long environmentId,
      String runtime,
      String model,
      String effort) {
    Agent agent =
        Agent.builder()
            .id(agentId)
            .ownerUserId(ACTOR)
            .name("assistant")
            .config(
                driver.equals(LocalAgentDriver.ID)
                    ? new AgentConfig.Local(environmentId, runtime, model, effort, null, List.of())
                    : new AgentConfig.Builtin(null, null, null, List.of()))
            .version(1L)
            .build();
    return new AgentRuntime(agent, null, null, List.of(), null);
  }
}
