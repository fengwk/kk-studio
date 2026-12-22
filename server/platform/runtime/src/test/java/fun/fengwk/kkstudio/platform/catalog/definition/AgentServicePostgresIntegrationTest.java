package fun.fengwk.kkstudio.platform.catalog.definition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.platform.catalog.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.configuration.AgentConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.model.ModelTestData;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalogSource;
import fun.fengwk.kkstudio.platform.environment.EnvironmentChangeNotifier;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.orchestration.CatalogAgentSnapshotAdapter;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** PostgreSQL service checks for LocalAgent constraints, owner isolation and archive lifecycle. */
class AgentServicePostgresIntegrationTest {
  private static JdbcClient jdbcClient;
  private static TransactionTemplate tx;
  private UUID owner;
  private UUID otherOwner;
  private UUID ownerEnvironment;
  private UUID otherOwnerEnvironment;
  private AgentRepository repository;
  private AgentService service;
  private List<UUID> revokedDelegations;

  @BeforeAll
  static void beforeAll() {
    SimpleDriverDataSource dataSource =
        new SimpleDriverDataSource(
            new Driver(),
            PostgresSchemaSupport.POSTGRES.getJdbcUrl(),
            PostgresSchemaSupport.POSTGRES.getUsername(),
            PostgresSchemaSupport.POSTGRES.getPassword());
    jdbcClient = JdbcClient.create(dataSource);
    tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
  }

  @BeforeEach
  void setUp() throws SQLException {
    try (Connection conn = PostgresSchemaSupport.newConnection()) {
      PostgresSchemaSupport.resetDatabase(conn);
      PostgresSchemaSupport.applyBaseline(conn);
    }
    owner = UUID.randomUUID();
    otherOwner = UUID.randomUUID();
    insertUser(owner, "owner" + owner.toString().substring(0, 8));
    insertUser(otherOwner, "other" + otherOwner.toString().substring(0, 8));
    ownerEnvironment = insertEnvironment(owner, "owner-env");
    otherOwnerEnvironment = insertEnvironment(otherOwner, "other-env");
    revokedDelegations = List.of();
    repository = new AgentRepository(jdbcClient);
    ObjectMapper mapper = JsonMapper.builder().build();
    service =
        new AgentService(
            repository,
            new AgentReferenceResolver(repository),
            new ModelRepository(jdbcClient),
            new ModelRuntimeConfigParser(mapper),
            new AgentConfigValidator(mock(RuntimeToolCatalogSource.class)),
            new AgentConfigCodec(mapper),
            new AgentAccessQuery(jdbcClient),
            mock(SharedAssetUsageQuery.class),
            new EnvironmentRepository(jdbcClient, mock(EnvironmentChangeNotifier.class)),
            mock(EnvironmentRegistry.class),
            (ApplicationEventPublisher)
                event -> {
                  if (event instanceof PlatformAccessRevokedEvent.AssetUnavailable unavailable) {
                    assertThat(unavailable.ownerId()).isEqualTo(owner);
                    assertThat(unavailable.type()).isEqualTo(AssetType.AGENT);
                  } else if (event
                      instanceof PlatformAccessRevokedEvent.AgentDelegationRemoved delegation) {
                    assertThat(delegation.ownerId()).isEqualTo(owner);
                    revokedDelegations = List.copyOf(delegation.removedSubagentIds());
                  }
                });
  }

  @Test
  void localAgentIsOwnerScopedAndArchiveRemovesSelectionAndProjection() {
    var mine = service.createAgent(owner, local("shared", "claude", "assistant", List.of()));
    var theirs =
        service.createAgent(
            otherOwner, local(otherOwnerEnvironment, "shared", "pi", null, List.of()));
    AgentUpdateDTO update = new AgentUpdateDTO();
    update.setExpectedVersion(mine.getVersion());
    update.setDriver("local");
    update.setEnvironmentId(ownerEnvironment);
    update.setRuntime("claude");
    update.setDescription("updated description");
    var edited = service.updateAgent(owner, mine.getId(), update);

    assertThat(edited.getName()).isEqualTo("shared");
    assertThat(edited.getDescription()).isEqualTo("updated description");
    assertThat(edited.getVersion()).isEqualTo(mine.getVersion() + 1);
    assertThat(edited.getDriver()).isEqualTo("local");
    assertThat(edited.getEnvironmentId()).isEqualTo(ownerEnvironment);
    assertThat(edited.getRuntime()).isEqualTo("claude");
    assertThat(edited.getNativeAgent()).isNull();
    assertThat(theirs.getId()).isNotEqualTo(edited.getId());
    assertThat(service.listAgents(owner))
        .extracting(dto -> dto.getId())
        .containsExactly(edited.getId());
    assertThat(service.listAgents(otherOwner))
        .extracting(dto -> dto.getId())
        .containsExactly(theirs.getId());
    assertThat(repository.lockReferences(owner, null, List.of(theirs.getId()))).isFalse();
    assertThrows(
        DomainException.class,
        () -> service.resolveSnapshot(edited.getId(), otherOwner, edited.getVersion()));

    var snapshot = service.resolveSnapshot(edited.getId(), owner, edited.getVersion());
    assertThat(snapshot.ownerUserId()).isEqualTo(owner);
    assertThat(snapshot.version()).isEqualTo(edited.getVersion());
    assertThat(snapshot.agent().environmentId()).isEqualTo(ownerEnvironment);
    assertThat(snapshot.agent().runtime()).isEqualTo("claude");
    var keys = List.of(new AgentSharedProjection.Key(owner, edited.getId()));
    assertThat(service.sharedProjections(keys))
        .extracting(AgentSharedProjection::runtime)
        .containsExactly("claude");

    var adapter =
        new CatalogAgentSnapshotAdapter(
            service, repository, new AgentAccessQuery(jdbcClient), JsonMapper.builder().build());
    var frozen = adapter.resolve(edited.getId(), null);
    var defaultFrozen = adapter.readDefault(edited.getId(), owner);
    var revisionDriver = adapter.readOwnerRevisionDriver(edited.getId(), owner);
    assertThat(revisionDriver.revision()).isEqualTo(edited.getVersion());
    assertThat(revisionDriver.driver()).isEqualTo("local");
    assertThat(defaultFrozen.agentId()).isEqualTo(edited.getId());
    assertThat(defaultFrozen.ownerId()).isEqualTo(owner);
    assertThat(defaultFrozen.effectiveParameters()).isEqualTo(frozen.effectiveParameters());
    assertThrows(DomainException.class, () -> adapter.readDefault(edited.getId(), otherOwner));
    assertThrows(
        DomainException.class, () -> adapter.readOwnerRevisionDriver(edited.getId(), otherOwner));
    assertThat(frozen.agentId()).isEqualTo(edited.getId());
    assertThat(frozen.ownerId()).isEqualTo(owner);
    assertThat(frozen.version()).isEqualTo(edited.getVersion().toString());
    assertThat(frozen.driverId()).isEqualTo("local");
    assertThat(frozen.settings().execution().driver()).isEqualTo("local");
    assertThat(frozen.effectiveParameters()).contains("\"runtime\":\"claude\"");
    assertThat(frozen.effectiveParameters())
        .contains("\"environmentId\":\"" + ownerEnvironment + "\"");
    assertThat(frozen.effectiveParameters()).contains("\"subagents\":[]");
    assertThat(frozen.effectiveParameters()).doesNotContain("credential", "password");

    tx.executeWithoutResult(
        status -> service.deleteAgent(owner, mine.getId(), edited.getVersion()));
    assertThat(service.sharedProjections(keys)).isEmpty();
    assertThrows(DomainException.class, () -> adapter.readDefault(edited.getId(), owner));
    assertThrows(
        DomainException.class, () -> adapter.readOwnerRevisionDriver(edited.getId(), owner));
    assertThrows(
        DomainException.class,
        () -> service.resolveSnapshot(edited.getId(), owner, edited.getVersion()));
    assertThat(service.listAgents(owner)).isEmpty();
    assertThrows(
        DomainException.class,
        () ->
            tx.executeWithoutResult(
                status -> service.deleteAgent(owner, mine.getId(), edited.getVersion())));
  }

  /** The pre-change Catalog explicitly rejected Local overrides before constructing a snapshot. */
  @Test
  void localOverrideIsFrozenInBothParameterViewsWithoutPersistingIt() {
    AgentCreateDTO input = local("local-override", "claude", null, List.of());
    input.setModel("default-model");
    input.setEffort("medium");
    var created = service.createAgent(owner, input);
    var adapter =
        new CatalogAgentSnapshotAdapter(
            service, repository, new AgentAccessQuery(jdbcClient), JsonMapper.builder().build());

    ExecutionSelection modelOnly = new ExecutionSelection("local", "{\"model\":\"request-model\"}");
    var changedModel =
        service.resolveSnapshot(created.getId(), owner, created.getVersion(), modelOnly);
    assertThat(changedModel.agent().model()).isEqualTo("request-model");
    assertThat(changedModel.agent().effort()).isEqualTo("medium");
    var frozenModel = adapter.resolve(created.getId(), owner, created.getVersion(), modelOnly);
    assertThat(frozenModel.settings().execution().driver()).isEqualTo("local");
    assertThat(frozenModel.settings().execution().settingsJson())
        .contains("request-model", "medium");
    assertThat(frozenModel.effectiveParameters()).contains("request-model", "medium");

    ExecutionSelection effortOnly = new ExecutionSelection("local", "{\"effort\":\"high\"}");
    var changedEffort =
        service.resolveSnapshot(created.getId(), owner, created.getVersion(), effortOnly);
    assertThat(changedEffort.agent().model()).isEqualTo("default-model");
    assertThat(changedEffort.agent().effort()).isEqualTo("high");
    var frozenEffort = adapter.resolve(created.getId(), owner, created.getVersion(), effortOnly);
    assertThat(frozenEffort.settings().execution().settingsJson())
        .contains("default-model", "high");
    assertThat(frozenEffort.effectiveParameters()).contains("default-model", "high");

    assertThat(repository.getById(owner, created.getId()).model()).isEqualTo("default-model");
    assertThat(repository.getById(owner, created.getId()).effort()).isEqualTo("medium");
    assertThrows(
        DomainException.class,
        () ->
            service.resolveSnapshot(
                created.getId(),
                owner,
                created.getVersion(),
                BuiltinExecution.of(new ModelSelection("model", null))));
  }

  /** Soft-deleting a referenced Agent releases its active name, model reference, and subagents. */
  @Test
  void softDeleteReleasesActiveNameModelAndOutgoingSubagents() {
    UUID modelId = insertBuiltinModel();
    var child = service.createAgent(owner, local("child-for-soft-delete", "pi", null, List.of()));
    AgentCreateDTO parentInput = new AgentCreateDTO();
    parentInput.setName("reusable-agent");
    parentInput.setDriver(BuiltinExecution.DRIVER);
    parentInput.setDefaultModelId(modelId);
    parentInput.setVariant("default");
    parentInput.setTools(List.of());
    parentInput.setSkills(List.of());
    parentInput.setSubagentIds(List.of(child.getId()));
    var parent = service.createAgent(owner, parentInput);
    UUID spaceId = UUID.randomUUID();
    UUID envId = UUID.randomUUID();
    jdbcClient
        .sql("insert into chat_space(id,title) values (:id,'schedule-space')")
        .param("id", spaceId)
        .update();
    jdbcClient
        .sql(
            "insert into environment(id,owner_user_id,name,config) values"
                + " (:id,:owner,'schedule-env','{}'::jsonb)")
        .param("id", envId)
        .param("owner", owner)
        .update();
    jdbcClient
        .sql(
            "insert into chat_space_schedule(id,space_id,title,message,enabled,trigger,"
                + "time_zone,owner_user_id,version,request_hash,target_kind,agent_id,"
                + "environment_id,cwd) values (:id,:space,'daily','ping',false,"
                + "'{\"type\":\"REPEAT\",\"frequency\":\"DAILY\",\"time\":\"09:00\"}'::jsonb,"
                + "'UTC',:owner,1,repeat('a',64),'NEW_SESSION',:agent,:env,'/work')")
        .param("id", UUID.randomUUID())
        .param("space", spaceId)
        .param("owner", owner)
        .param("agent", parent.getId())
        .param("env", envId)
        .update();

    tx.executeWithoutResult(
        status ->
            service.deleteAgent(
                owner,
                service.listAgents(owner).stream()
                    .filter(a -> a.getName().equals("reusable-agent"))
                    .findFirst()
                    .orElseThrow()
                    .getId(),
                parent.getVersion()));

    assertThat(service.listAgents(owner))
        .extracting(AgentDTO::getName)
        .containsExactly(child.getName());
    Agent deletedRow = repository.getById(owner, parent.getId());
    assertThat(deletedRow).isNotNull();
    assertThat(deletedRow.deleted()).isTrue();
    assertThat(deletedRow.defaultModelId()).isNull();
    // Outgoing subagent edge was cleared so child can now be deleted too.
    tx.executeWithoutResult(
        status -> service.deleteAgent(owner, child.getId(), child.getVersion()));
    assertThat(repository.getById(owner, child.getId())).isNull();
    // Active name was released so a new Agent with the same name can be created immediately.
    var recreated = service.createAgent(owner, local("reusable-agent", "pi", null, List.of()));
    assertThat(recreated.getId()).isNotEqualTo(parent.getId());
  }

  @Test
  void rejectsAmbiguousSubagentNamesAndIncompatibleLocalEnvironments() {
    UUID secondEnvironment = UUID.randomUUID();
    jdbcClient
        .sql(
            "insert into environment(id,owner_user_id,name,config) values(:id,:owner,'second-local-environment','{}'::jsonb)")
        .param("id", secondEnvironment)
        .param("owner", owner)
        .update();
    var first = service.createAgent(owner, local("pi", "pi", null, List.of()));
    var second = service.createAgent(owner, local(secondEnvironment, "pi", "pi", null, List.of()));
    AgentCreateDTO parent = new AgentCreateDTO();
    parent.setName("parent-selection");
    parent.setDriver("builtin");
    parent.setDefaultModelId(insertBuiltinModel());
    parent.setVariant("default");
    parent.setTools(List.of());
    parent.setSkills(List.of());
    parent.setSubagentIds(List.of(first.getId(), second.getId()));
    assertThatThrownBy(() -> service.createAgent(owner, parent))
        .isInstanceOf(DomainException.class)
        .hasMessageContaining("Subagent names must be unique");
    jdbcClient
        .sql("update agent set name='claude' where id=:id")
        .param("id", second.getId())
        .update();
    assertThatThrownBy(() -> service.createAgent(owner, parent))
        .isInstanceOf(DomainException.class)
        .hasMessageContaining("same execution Environment");
    parent.setSubagentIds(List.of(first.getId()));
    var created = service.createAgent(owner, parent);
    jdbcClient
        .sql("update agent set name='renamed-pi' where id=:id")
        .param("id", first.getId())
        .update();
    assertThat(service.getAgent(owner, created.getId()).getSubagentIds())
        .containsExactly(first.getId());
    assertThat(repository.getById(owner, created.getId()).subagentNames())
        .containsExactly("renamed-pi");
  }

  @Test
  void updatesOnlyChangedDelegationEdgesAndRevokesOnlyRemovedEdges() {
    var child = service.createAgent(owner, local("child", "pi", null, List.of()));
    var retained = service.createAgent(owner, local("retained", "pi", null, List.of()));
    var added = service.createAgent(owner, local("added", "pi", null, List.of()));
    UUID modelId = insertBuiltinModel();
    AgentCreateDTO parentInput = new AgentCreateDTO();
    parentInput.setName("parent");
    parentInput.setDriver(BuiltinExecution.DRIVER);
    parentInput.setDefaultModelId(modelId);
    parentInput.setVariant("default");
    parentInput.setTools(List.of());
    parentInput.setSkills(List.of());
    parentInput.setSubagentIds(List.of(child.getId(), retained.getId()));
    var parent = service.createAgent(owner, parentInput);
    String originalChildRow = delegationRow(parent.getId(), child.getId());
    String originalRetainedRow = delegationRow(parent.getId(), retained.getId());
    AgentUpdateDTO update = new AgentUpdateDTO();
    update.setExpectedVersion(parent.getVersion());
    update.setDriver(BuiltinExecution.DRIVER);
    update.setDefaultModelId(modelId);
    update.setVariant("default");
    update.setTools(List.of());
    update.setSkills(List.of());
    update.setDescription("updated description");
    update.setSubagentIds(List.of(retained.getId(), child.getId()));
    var edited =
        tx.execute(
            status ->
                service.updateAgent(
                    owner,
                    service.listAgents(owner).stream()
                        .filter(a -> a.getName().equals("parent"))
                        .findFirst()
                        .orElseThrow()
                        .getId(),
                    update));

    assertThat(edited.getDescription()).isEqualTo("updated description");
    assertThat(edited.getVersion()).isEqualTo(parent.getVersion() + 1);
    assertThat(revokedDelegations).isEmpty();
    assertThat(delegationRow(parent.getId(), child.getId())).isEqualTo(originalChildRow);
    assertThat(delegationRow(parent.getId(), retained.getId())).isEqualTo(originalRetainedRow);

    update.setExpectedVersion(edited.getVersion());
    update.setSubagentIds(List.of(retained.getId(), added.getId()));
    var result =
        tx.execute(
            status ->
                service.updateAgent(
                    owner,
                    service.listAgents(owner).stream()
                        .filter(a -> a.getName().equals("parent"))
                        .findFirst()
                        .orElseThrow()
                        .getId(),
                    update));

    assertThat(revokedDelegations).containsExactly(child.getId());
    assertThat(result.getSubagentIds()).containsExactlyInAnyOrder(retained.getId(), added.getId());
    assertThat(result.getVersion()).isEqualTo(edited.getVersion() + 1);
    assertThat(delegationRow(parent.getId(), retained.getId())).isEqualTo(originalRetainedRow);
  }

  private String delegationRow(UUID parent, UUID child) {
    return jdbcClient
        .sql(
            "select ctid::text from agent_subagent where owner_user_id=:owner"
                + " and agent_id=:parent and subagent_id=:child")
        .param("owner", owner)
        .param("parent", parent)
        .param("child", child)
        .query(String.class)
        .single();
  }

  @Test
  void hardDeleteReportsInboundSubagentUseAsResourceConflict() {
    var target = service.createAgent(owner, local("target", "pi", null, List.of()));
    var parent = service.createAgent(owner, local("parent", "pi", null, List.of()));
    jdbcClient
        .sql(
            "insert into agent_subagent(owner_user_id,agent_id,subagent_id) values"
                + " (:owner,:parent,:child)")
        .param("owner", owner)
        .param("parent", parent.getId())
        .param("child", target.getId())
        .update();

    DomainException conflict =
        assertThrows(
            DomainException.class,
            () ->
                tx.executeWithoutResult(
                    status ->
                        service.deleteAgent(
                            owner,
                            service.listAgents(owner).stream()
                                .filter(a -> a.getName().equals("target"))
                                .findFirst()
                                .orElseThrow()
                                .getId(),
                            target.getVersion())));
    assertThat(conflict.code()).hasToString("IN_USE");

    tx.executeWithoutResult(
        status ->
            service.deleteAgent(
                owner,
                service.listAgents(owner).stream()
                    .filter(a -> a.getName().equals("parent"))
                    .findFirst()
                    .orElseThrow()
                    .getId(),
                parent.getVersion()));
    tx.executeWithoutResult(
        status ->
            service.deleteAgent(
                owner,
                service.listAgents(owner).stream()
                    .filter(a -> a.getName().equals("target"))
                    .findFirst()
                    .orElseThrow()
                    .getId(),
                target.getVersion()));
  }

  @Test
  void localRuntimeCapabilitiesRejectUnsupportedArguments() {
    assertImportAndApplicationReject(local("unknown-runtime", "unknown", null, List.of()));
    assertImportAndApplicationReject(local("pi-args", "pi", null, List.of("--flag")));
    assertImportAndApplicationReject(local("dsh-args", "dsh", null, List.of("--flag")));
    assertImportAndApplicationReject(local("bottega-args", "bottega", null, List.of("--flag")));
    assertImportAndApplicationReject(local("codex-native", "codex", "worker", List.of()));
    assertImportAndApplicationReject(localWithSkills("codebuddy", List.of("review")));
    assertImportAndApplicationReject(localWithSkills("devin", List.of("review")));
  }

  @Test
  void acceptsAllSupportedLocalRuntimesAndRuntimeSpecificConstraints() {
    List<String> runtimes =
        List.of(
            "claude",
            "codex",
            "opencode",
            "pi",
            "antigravity",
            "bottega",
            "codebuddy",
            "devin",
            "dsh",
            "factory",
            "grok",
            "kimi",
            "muse",
            "qwen",
            "qoder");
    for (String runtime : runtimes) {
      AgentCreateDTO dto = localWithSkills(runtime, List.of("review"));
      if ("codebuddy".equals(runtime) || "devin".equals(runtime)) {
        assertThrows(DomainException.class, () -> service.createAgent(owner, dto));
        dto.setSkills(List.of());
      }
      if (!List.of("pi", "dsh", "bottega").contains(runtime)) {
        dto.setLaunchArgs(List.of("--flag"));
      }
      if ("claude".equals(runtime)) {
        dto.setNativeAgent("general-purpose");
      }
      var created = service.createAgent(owner, dto);
      assertThat(created.getRuntime()).isEqualTo(runtime);
      assertThat(created.getEnvironmentId()).isEqualTo(ownerEnvironment);
    }
  }

  @Test
  void localAgentRequiresOwnedEnvironmentAndAllowsOfflineOrRemovedEnvironmentEdits() {
    AgentCreateDTO missing = local("missing-env", "claude", null, List.of());
    missing.setEnvironmentId(null);
    assertThat(
            assertThrows(DomainException.class, () -> service.createAgent(owner, missing)).code())
        .hasToString("VALIDATION");

    AgentCreateDTO foreign = local(otherOwnerEnvironment, "foreign-env", "claude", null, List.of());
    assertThat(
            assertThrows(DomainException.class, () -> service.createAgent(owner, foreign)).code())
        .hasToString("VALIDATION");

    var created = service.createAgent(owner, local("offline-env", "claude", null, List.of()));
    assertThat(created.getEnvironmentId()).isEqualTo(ownerEnvironment);

    // Offline (never connected) Environment remains editable.
    AgentUpdateDTO update = new AgentUpdateDTO();
    update.setExpectedVersion(created.getVersion());
    update.setDriver("local");
    update.setEnvironmentId(ownerEnvironment);
    update.setRuntime("claude");
    update.setDescription("offline edit");
    var offlineEdited =
        service.updateAgent(
            owner,
            service.listAgents(owner).stream()
                .filter(a -> a.getName().equals("offline-env"))
                .findFirst()
                .orElseThrow()
                .getId(),
            update);
    assertThat(offlineEdited.getDescription()).isEqualTo("offline edit");
    assertThat(offlineEdited.getEnvironmentId()).isEqualTo(ownerEnvironment);

    // A removed Environment keeps its ID until the owner explicitly rebinds.
    jdbcClient
        .sql("update environment set deleted_at=current_timestamp where id=:id")
        .param("id", ownerEnvironment)
        .update();
    update.setExpectedVersion(offlineEdited.getVersion());
    update.setDescription("edit after environment removal");
    var retained =
        service.updateAgent(
            owner,
            service.listAgents(owner).stream()
                .filter(a -> a.getName().equals("offline-env"))
                .findFirst()
                .orElseThrow()
                .getId(),
            update);
    assertThat(retained.getEnvironmentId()).isEqualTo(ownerEnvironment);
    assertThat(retained.getDescription()).isEqualTo("edit after environment removal");
    assertThat(
            service
                .resolveSnapshot(retained.getId(), owner, retained.getVersion())
                .agent()
                .environmentId())
        .isEqualTo(ownerEnvironment);

    // Explicit rebinding must target another active owned Environment.
    update.setExpectedVersion(retained.getVersion());
    update.setEnvironmentId(otherOwnerEnvironment);
    assertThat(
            assertThrows(
                    DomainException.class,
                    () ->
                        service.updateAgent(
                            owner,
                            service.listAgents(owner).stream()
                                .filter(a -> a.getName().equals("offline-env"))
                                .findFirst()
                                .orElseThrow()
                                .getId(),
                            update))
                .code())
        .hasToString("VALIDATION");
    UUID reboundEnvironment = insertEnvironment(owner, "rebound-env");
    update.setEnvironmentId(reboundEnvironment);
    var rebound =
        service.updateAgent(
            owner,
            service.listAgents(owner).stream()
                .filter(a -> a.getName().equals("offline-env"))
                .findFirst()
                .orElseThrow()
                .getId(),
            update);
    assertThat(rebound.getEnvironmentId()).isEqualTo(reboundEnvironment);
  }

  @Test
  void localAgentSkillsAreTrimmedOrderedAndBounded() {
    AgentCreateDTO input = localWithSkills("claude", List.of(" review ", "Git Helper", "制图"));
    var created = service.createAgent(owner, input);
    assertThat(created.getSkills()).containsExactly("review", "Git Helper", "制图");
    assertThat(repository.getById(owner, created.getId()).skills())
        .containsExactly("review", "Git Helper", "制图");
    assertThat(
            jdbcClient
                .sql("select environment_id::text from agent where id=:id")
                .param("id", created.getId())
                .query(String.class)
                .single())
        .isEqualTo(ownerEnvironment.toString());
    assertThat(
            jdbcClient
                .sql("select jsonb_exists(config, 'environmentId') from agent where id=:id")
                .param("id", created.getId())
                .query(Boolean.class)
                .single())
        .isFalse();
    assertThat(
            jdbcClient
                .sql("select config->>'skills' from agent where id=:id")
                .param("id", created.getId())
                .query(String.class)
                .single())
        .contains("Git Helper", "制图");

    AgentCreateDTO duplicate = localWithSkills("claude", List.of("review", " review "));
    assertThat(
            assertThrows(DomainException.class, () -> service.createAgent(owner, duplicate))
                .getMessage())
        .contains("agent config skills must not contain duplicates: review");

    AgentCreateDTO tooMany = localWithSkills("claude", tooManySkills(129));
    assertThat(
            assertThrows(DomainException.class, () -> service.createAgent(owner, tooMany))
                .getMessage())
        .contains("at most 128");

    AgentCreateDTO tooLong = localWithSkills("claude", List.of("x".repeat(129)));
    assertThat(
            assertThrows(DomainException.class, () -> service.createAgent(owner, tooLong))
                .getMessage())
        .contains("canonical names");

    AgentCreateDTO control = localWithSkills("claude", List.of("line\nbreak"));
    assertThat(
            assertThrows(DomainException.class, () -> service.createAgent(owner, control))
                .getMessage())
        .contains("canonical names");
  }

  @Test
  void snapshotCarriesOnlyAgentEnvironmentIdAndBuiltinUsesNull() {
    var local = service.createAgent(owner, local("snapshot-env", "claude", null, List.of()));
    var adapter =
        new CatalogAgentSnapshotAdapter(
            service, repository, new AgentAccessQuery(jdbcClient), JsonMapper.builder().build());
    var localSnapshot = adapter.resolve(local.getId(), null);
    var localParameters =
        JsonMapper.builder().build().readTree(localSnapshot.effectiveParameters());
    assertThat(localParameters.has("environmentId")).isFalse();
    assertThat(localParameters.path("agent").path("environmentId").asString())
        .isEqualTo(ownerEnvironment.toString());

    UUID modelId = insertBuiltinModel();
    AgentCreateDTO builtinInput = new AgentCreateDTO();
    builtinInput.setName("snapshot-builtin");
    builtinInput.setDriver(BuiltinExecution.DRIVER);
    builtinInput.setDefaultModelId(modelId);
    builtinInput.setVariant("default");
    builtinInput.setEnvironmentId(ownerEnvironment);
    assertThat(
            assertThrows(DomainException.class, () -> service.createAgent(owner, builtinInput))
                .code())
        .hasToString("VALIDATION");
    builtinInput.setEnvironmentId(null);
    var builtin = service.createAgent(owner, builtinInput);
    assertThat(builtin.getEnvironmentId()).isNull();
    var builtinSnapshot = adapter.resolve(builtin.getId(), null);
    var builtinParameters =
        JsonMapper.builder().build().readTree(builtinSnapshot.effectiveParameters());
    assertThat(builtinParameters.has("environmentId")).isFalse();
    assertThat(builtinParameters.path("agent").path("environmentId").isNull()).isTrue();
  }

  private void assertImportAndApplicationReject(AgentCreateDTO dto) {
    DomainException importError =
        assertThrows(DomainException.class, () -> service.validateImport(dto.getName(), dto));
    DomainException applicationError =
        assertThrows(DomainException.class, () -> service.createAgent(owner, dto));
    assertThat(importError.getMessage()).isEqualTo(applicationError.getMessage());
  }

  @Test
  void nullItemsInRequestListsAreValidationErrors() {
    AgentCreateDTO withNullArgument =
        local("null-arg", "claude", null, Arrays.asList((String) null));
    assertThrows(DomainException.class, () -> service.createAgent(owner, withNullArgument));

    AgentCreateDTO withNullSubagent = local("null-subagent", "claude", null, List.of());
    withNullSubagent.setSubagentIds(Arrays.asList((UUID) null));
    assertThrows(DomainException.class, () -> service.createAgent(owner, withNullSubagent));
  }

  private UUID insertBuiltinModel() {
    UUID providerId = UUID.randomUUID();
    UUID modelId = UUID.randomUUID();
    jdbcClient
        .sql(
            "insert into provider(id,owner_user_id,name,kind,config) values"
                + " (:id,:owner,'builtin-provider','openai','{}'::jsonb)")
        .param("id", providerId)
        .param("owner", owner)
        .update();
    jdbcClient
        .sql(
            "insert into model(id,owner_user_id,name,kind,provider_id,upstream_model_id,config) values"
                + " (:id,:owner,'builtin-model','MODEL',:provider,'wire-model',cast(:config as jsonb))")
        .param("id", modelId)
        .param("owner", owner)
        .param("provider", providerId)
        .param(
            "config",
            JsonMapper.builder().build().writeValueAsString(ModelTestData.executableConfig()))
        .update();
    return modelId;
  }

  private UUID insertEnvironment(UUID ownerId, String name) {
    UUID id = UUID.randomUUID();
    jdbcClient
        .sql(
            "insert into environment(id,owner_user_id,name,config) values"
                + " (:id,:owner,:name,'{}'::jsonb)")
        .param("id", id)
        .param("owner", ownerId)
        .param("name", name + "-" + id.toString().substring(0, 8))
        .update();
    return id;
  }

  private void insertUser(UUID id, String username) {
    jdbcClient
        .sql(
            "insert into studio_user(id,username,password_hash,role) values"
                + " (:id,:name,'test-hash','USER')")
        .param("id", id)
        .param("name", username)
        .update();
  }

  private AgentCreateDTO local(String name, String runtime, String nativeAgent, List<String> args) {
    return local(ownerEnvironment, name, runtime, nativeAgent, args);
  }

  private static AgentCreateDTO local(
      UUID environmentId, String name, String runtime, String nativeAgent, List<String> args) {
    AgentCreateDTO dto = new AgentCreateDTO();
    dto.setName(name);
    dto.setDriver("local");
    dto.setEnvironmentId(environmentId);
    dto.setRuntime(runtime);
    dto.setNativeAgent(nativeAgent);
    dto.setLaunchArgs(args);
    return dto;
  }

  private AgentCreateDTO localWithSkills(String runtime, List<String> skills) {
    AgentCreateDTO dto = local(ownerEnvironment, runtime + "-skills", runtime, null, List.of());
    dto.setSkills(skills);
    return dto;
  }

  private static List<String> tooManySkills(int count) {
    List<String> skills = new ArrayList<>();
    for (int index = 0; index < count; index++) {
      skills.add("skill-" + index);
    }
    return skills;
  }
}
