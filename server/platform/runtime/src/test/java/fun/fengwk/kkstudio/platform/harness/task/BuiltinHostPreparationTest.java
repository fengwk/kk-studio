package fun.fengwk.kkstudio.platform.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity.Placement;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.config.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.LiveEnvironmentStatus;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.local.LocalTurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStore;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;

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
  private static final UUID DAEMON_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
  private static final String CWD = "/work/project";
  private static final List<UUID> SKILLS = List.of(UUID.randomUUID(), UUID.randomUUID());
  private static final String BUILTIN_AGENTS_MD_PATH = "/work/shared/AGENTS.md";

  @AfterEach
  void clearTransactionFlag() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  @Test
  void preparesAndFreezesHostContextForTheSelectedHostAndCwd() throws Exception {
    Fixture fixture = fixture(true, true);

    TurnPreparation.Selection selection =
        fixture.select(agent("[]"), placement(), TurnPreparation.Purpose.MESSAGE);
    TurnPreparation.Prepared prepared = fixture.preparation().prepare(selection, fixture.stamp());
    String frozen = fixture.freeze(prepared, selection);

    verify(fixture.queries(), never()).ready(ENVIRONMENT_ID);
    verify(fixture.skills()).sync(fixture.stamp(), SKILLS, false);
    verify(fixture.queries())
        .agentContext(fixture.stamp(), CWD, SKILLS, List.of(BUILTIN_AGENTS_MD_PATH), false, false);
    var frozenNode = HarnessJson.STRICT.readTree(frozen);
    var builtin = frozenNode.required("builtin");
    var host = builtin.required("host");
    assertNotNull(host);
    assertEquals("review", host.required("skills").get(0).required("name").asString());
    assertEquals(
        "/work/skills/review/SKILL.md", host.required("skills").get(0).required("path").asString());
    assertEquals("Use concise diffs", host.required("rules").get(0).required("content").asString());
    assertEquals(1, host.required("skills").size());
    assertEquals("x86_64", builtin.required("collaboration").required("architecture").asString());
    assertEquals(
        "Work environment",
        builtin
            .required("collaboration")
            .required("environment")
            .required("environmentName")
            .asString());
  }

  @Test
  void missingEnvironmentConfigUsesCanonicalBuiltinAgentsPaths() {
    Fixture fixture = fixture(false, true);
    var selection = fixture.select(agent("[]"), placement(), TurnPreparation.Purpose.MESSAGE);

    fixture.preparation().prepare(selection);

    verify(fixture.queries())
        .agentContext(
            fixture.stamp(),
            CWD,
            SKILLS,
            DaemonConfigDTO.DEFAULT_BUILTIN_AGENTS_MD_PATHS,
            false,
            false);
  }

  @Test
  void emptyConfiguredBuiltinAgentsPathsDisableRuleLoading() {
    Fixture fixture = fixture(List.of(), true);
    var selection = fixture.select(agent("[]"), placement(), TurnPreparation.Purpose.MESSAGE);

    fixture.preparation().prepare(selection);

    verify(fixture.queries()).agentContext(fixture.stamp(), CWD, SKILLS, List.of(), false, false);
  }

  @Test
  void unavailableHostProducesAnExplicitPreparationProblem() {
    Fixture fixture = fixture(false, false);
    var selection = fixture.select(agent("[]"), placement(), TurnPreparation.Purpose.MESSAGE);

    DomainException failure =
        assertThrows(DomainException.class, () -> fixture.preparation().prepare(selection));

    assertEquals("AGENT_CONTEXT_UNAVAILABLE", failure.reason());
    verify(fixture.queries()).ready(ENVIRONMENT_ID);
  }

  @Test
  void hostQueryFailureIsNotFrozenAsAnEmptyContext() {
    Fixture fixture = fixture(true, true);
    when(fixture
            .queries()
            .agentContext(
                fixture.stamp(), CWD, SKILLS, List.of(BUILTIN_AGENTS_MD_PATH), false, false))
        .thenThrow(EnvironmentHostQueries.unavailable("private host diagnostic"));
    var selection = fixture.select(agent("[]"), placement(), TurnPreparation.Purpose.MESSAGE);

    DomainException failure =
        assertThrows(DomainException.class, () -> fixture.preparation().prepare(selection));

    assertEquals(EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE, failure.reason());
  }

  @Test
  void noSelectedEnvironmentSkipsHostPreparation() {
    Fixture fixture = fixture(false, true);
    AgentRuntime original = agent("[]");
    var selection = fixture.select(original, null, TurnPreparation.Purpose.MESSAGE);

    var prepared = fixture.preparation().prepare(selection);
    String frozen = fixture.freeze(prepared, selection);

    assertEquals("{}", frozen);
    verifyNoInteractions(
        fixture.queries(), fixture.environmentRepository(), fixture.environmentRegistry());
  }

  @Test
  void compactionSkipsBuiltinHostPreparationEvenWithPlacement() {
    Fixture fixture = fixture(true, true);
    AgentRuntime original = agent("[\"shell\"]");
    var selection = fixture.select(original, placement(), TurnPreparation.Purpose.COMPACTION);

    TurnPreparation.Prepared prepared = fixture.preparation().prepare(selection);
    String frozen = fixture.freeze(prepared, selection);

    assertEquals("{}", frozen);
    verifyNoInteractions(fixture.queries(), fixture.skills());
  }

  @Test
  void changedEnvironmentVersionCannotReuseTheOldHostRead() {
    Fixture fixture = fixture(true, true);
    var original = agent("[]");
    var selected = fixture.select(original, placement(), TurnPreparation.Purpose.MESSAGE);
    var prepared = fixture.preparation().prepare(selected);
    fixture.environmentRepository().getById(ENVIRONMENT_UUID).setVersion(4L);
    var current = fixture.select(original, placement(), TurnPreparation.Purpose.MESSAGE);

    var failure = assertThrows(DomainException.class, () -> fixture.freeze(prepared, current));

    assertEquals("TURN_SELECTION_CHANGED", failure.reason());
  }

  private static Fixture fixture(boolean withAgentsPath, boolean online) {
    return fixture(withAgentsPath ? List.of(BUILTIN_AGENTS_MD_PATH) : null, online);
  }

  private static Fixture fixture(List<String> builtinAgentsMdPaths, boolean online) {
    EnvironmentRepository environments = mock(EnvironmentRepository.class);
    EnvironmentRegistry connections = mock(EnvironmentRegistry.class);
    Environment environment = new Environment();
    environment.setId(ENVIRONMENT_UUID);
    environment.setName("Work environment");
    environment.setNote("A test environment");
    environment.setVersion(3L);
    if (builtinAgentsMdPaths != null) {
      DaemonConfigDTO daemonConfig = new DaemonConfigDTO();
      daemonConfig.setBuiltinAgentsMdPaths(builtinAgentsMdPaths);
      environment.setConfigJson(DaemonConfigCodec.write(daemonConfig));
    }
    when(environments.getById(ENVIRONMENT_UUID)).thenReturn(environment);
    DaemonHostInfo host =
        new DaemonHostInfo(
            DaemonOperatingSystem.LINUX, "UTC", "developer", "/srv/fixture-home", "/tmp", "x86_64");
    EnvironmentConnection connection =
        new EnvironmentConnection(
            UUID.randomUUID(),
            DAEMON_ID,
            LiveEnvironmentStatus.READY,
            new DaemonReadyMetadata("1.0.0", host),
            List.of(),
            Instant.now(),
            Instant.now().plusSeconds(60),
            List.of());
    when(connections.find(ENVIRONMENT_ID))
        .thenReturn(online ? Optional.of(connection) : Optional.empty());
    var spaces = mock(SpaceRelations.class);
    when(spaces.title(SPACE_ID)).thenReturn(Optional.of("Shared space"));

    var queries = mock(EnvironmentHostQueries.class);
    var stamp = new HostStamp(ENVIRONMENT_ID, DAEMON_ID);
    when(queries.ready(ENVIRONMENT_ID)).thenReturn(online ? Optional.of(stamp) : Optional.empty());
    List<String> expectedPaths =
        builtinAgentsMdPaths == null
            ? DaemonConfigDTO.DEFAULT_BUILTIN_AGENTS_MD_PATHS
            : builtinAgentsMdPaths;
    when(queries.agentContext(stamp, CWD, SKILLS, expectedPaths, false, false))
        .thenReturn(
            new HostAgentContext(
                List.of(
                    new HostAgentContext.Skill(
                        "review", "Review code", "/work/skills/review/SKILL.md")),
                List.of(
                    new HostAgentContext.Rule("/work/project/AGENTS.md", "Use concise diffs"))));

    var skills = mock(SkillRelay.class);
    return new Fixture(
        skills,
        new TurnPreparation(
            spaces,
            environments,
            connections,
            queries,
            skills,
            mock(LocalTurnPreparation.class),
            mock(PluginCatalogRuntime.class),
            new PluginRegistry(List.of()),
            mock(PluginConfigurationRepository.class),
            mock(PluginCredentialStore.class)),
        environments,
        connections,
        queries,
        stamp);
  }

  private static AgentRuntime agent(String tools) {
    UUID owner = UUID.randomUUID();
    UUID agentId = UUID.randomUUID();
    Agent agent =
        Agent.builder()
            .id(agentId)
            .ownerUserId(owner)
            .name("assistant")
            .config(
                new AgentConfig.Builtin(
                    null, null, null, tools.contains("shell") ? List.of("shell") : List.of()))
            .skillIds(SKILLS)
            .version(1L)
            .build();
    return new AgentRuntime(agent, null, null, List.of(), null);
  }

  private static Placement placement() {
    return new Placement(ENVIRONMENT_UUID, new UUID(0L, 998L), CWD);
  }

  private record Fixture(
      SkillRelay skills,
      TurnPreparation preparation,
      EnvironmentRepository environmentRepository,
      EnvironmentRegistry environmentRegistry,
      EnvironmentHostQueries queries,
      HostStamp stamp) {

    private TurnPreparation.Selection select(
        AgentRuntime agent, Placement placement, TurnPreparation.Purpose purpose) {
      TransactionSynchronizationManager.setActualTransactionActive(true);
      try {
        return preparation.select(
            purpose,
            agent.ownerId(),
            new TurnPreparation.Target(SPACE_ID, ENVIRONMENT_UUID),
            SPACE_ID,
            placement,
            agent);
      } finally {
        TransactionSynchronizationManager.setActualTransactionActive(false);
      }
    }

    private String freeze(TurnPreparation.Prepared prepared, TurnPreparation.Selection selection) {
      TransactionSynchronizationManager.setActualTransactionActive(true);
      try {
        return preparation.freeze(prepared, selection);
      } finally {
        TransactionSynchronizationManager.setActualTransactionActive(false);
      }
    }
  }
}
