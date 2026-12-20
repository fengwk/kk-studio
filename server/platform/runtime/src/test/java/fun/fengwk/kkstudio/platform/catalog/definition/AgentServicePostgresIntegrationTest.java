package fun.fengwk.kkstudio.platform.catalog.definition;

import static org.assertj.core.api.Assertions.assertThat;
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
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.orchestration.CatalogAgentSnapshotAdapter;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** PostgreSQL service checks for LocalAgent constraints, owner isolation and archive lifecycle. */
class AgentServicePostgresIntegrationTest {
  private static JdbcClient jdbcClient;
  private static TransactionTemplate tx;
  private UUID owner;
  private UUID otherOwner;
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
    var theirs = service.createAgent(otherOwner, local("shared", "pi", null, List.of()));
    AgentUpdateDTO update = new AgentUpdateDTO();
    update.setExpectedVersion(mine.getVersion());
    update.setDriver("local");
    update.setRuntime("claude");
    update.setDescription("updated description");
    var edited = service.updateAgent(owner, "shared", update);

    assertThat(edited.getName()).isEqualTo("shared");
    assertThat(edited.getDescription()).isEqualTo("updated description");
    assertThat(edited.getVersion()).isEqualTo(mine.getVersion() + 1);
    assertThat(edited.getDriver()).isEqualTo("local");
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
    assertThat(frozen.effectiveParameters()).contains("\"subagents\":[]");
    assertThat(frozen.effectiveParameters()).doesNotContain("credential", "password");

    tx.executeWithoutResult(status -> service.deleteAgent(owner, "shared", edited.getVersion()));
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
                status -> service.deleteAgent(owner, "shared", edited.getVersion())));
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
            "insert into environment(id,owner_user_id,name,daemon_config) values"
                + " (:id,:owner,'schedule-env','{}'::jsonb)")
        .param("id", envId)
        .param("owner", owner)
        .update();
    jdbcClient
        .sql(
            "insert into chat_space_schedule(id,chat_space_id,title,message,enabled,trigger,"
                + "time_zone,owner_user_id,version,create_request_hash,target_type,agent_id,"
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
        status -> service.deleteAgent(owner, "reusable-agent", parent.getVersion()));

    assertThat(service.listAgents(owner))
        .extracting(AgentDTO::getName)
        .containsExactly(child.getName());
    Agent deletedRow = repository.getById(owner, parent.getId());
    assertThat(deletedRow).isNotNull();
    assertThat(deletedRow.deleted()).isTrue();
    assertThat(deletedRow.defaultModelId()).isNull();
    // Outgoing subagent edge was cleared so child can now be deleted too.
    tx.executeWithoutResult(
        status -> service.deleteAgent(owner, child.getName(), child.getVersion()));
    assertThat(repository.getById(owner, child.getId())).isNull();
    // Active name was released so a new Agent with the same name can be created immediately.
    var recreated = service.createAgent(owner, local("reusable-agent", "pi", null, List.of()));
    assertThat(recreated.getId()).isNotEqualTo(parent.getId());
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
    var edited = tx.execute(status -> service.updateAgent(owner, "parent", update));

    assertThat(edited.getDescription()).isEqualTo("updated description");
    assertThat(edited.getVersion()).isEqualTo(parent.getVersion() + 1);
    assertThat(revokedDelegations).isEmpty();
    assertThat(delegationRow(parent.getId(), child.getId())).isEqualTo(originalChildRow);
    assertThat(delegationRow(parent.getId(), retained.getId())).isEqualTo(originalRetainedRow);

    update.setExpectedVersion(edited.getVersion());
    update.setSubagentIds(List.of(retained.getId(), added.getId()));
    var result = tx.execute(status -> service.updateAgent(owner, "parent", update));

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
                    status -> service.deleteAgent(owner, "target", target.getVersion())));
    assertThat(conflict.code()).hasToString("IN_USE");

    tx.executeWithoutResult(status -> service.deleteAgent(owner, "parent", parent.getVersion()));
    tx.executeWithoutResult(status -> service.deleteAgent(owner, "target", target.getVersion()));
  }

  @Test
  void localRuntimeCapabilitiesRejectUnsupportedArguments() {
    assertImportAndApplicationReject(local("unknown-runtime", "unknown", null, List.of()));
    assertImportAndApplicationReject(local("pi-args", "pi", null, List.of("--flag")));
    assertImportAndApplicationReject(local("codex-native", "codex", "worker", List.of()));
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
            "insert into provider(id,owner_user_id,name,provider_type,config) values"
                + " (:id,:owner,'builtin-provider','openai','{}'::jsonb)")
        .param("id", providerId)
        .param("owner", owner)
        .update();
    jdbcClient
        .sql(
            "insert into model(id,owner_user_id,name,kind,provider_id,model_id,config) values"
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

  private void insertUser(UUID id, String username) {
    jdbcClient
        .sql(
            "insert into studio_user(id,username,password_hash,role) values"
                + " (:id,:name,'test-hash','USER')")
        .param("id", id)
        .param("name", username)
        .update();
  }

  private static AgentCreateDTO local(
      String name, String runtime, String nativeAgent, List<String> args) {
    AgentCreateDTO dto = new AgentCreateDTO();
    dto.setName(name);
    dto.setDriver("local");
    dto.setRuntime(runtime);
    dto.setNativeAgent(nativeAgent);
    dto.setLaunchArgs(args);
    return dto;
  }
}
