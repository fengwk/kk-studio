package fun.fengwk.kkstudio.platform.catalog.definition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.platform.catalog.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.configuration.AgentConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.model.ModelTestData;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalogSource;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.ProductAccessRevocation;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/** PostgreSQL service checks for LocalAgent constraints, owner isolation and archive lifecycle. */
class AgentServicePostgresIntegrationTest {
  private static JdbcClient jdbcClient;
  private UUID owner;
  private UUID otherOwner;
  private AgentRepository repository;
  private AgentService service;
  private List<UUID> revokedDelegations;

  @BeforeAll
  static void beforeAll() {
    jdbcClient =
        JdbcClient.create(
            new SimpleDriverDataSource(
                new Driver(),
                PostgresSchemaSupport.POSTGRES.getJdbcUrl(),
                PostgresSchemaSupport.POSTGRES.getUsername(),
                PostgresSchemaSupport.POSTGRES.getPassword()));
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
            new ProductAccessRevocation() {
              @Override
              public void archiveAsset(
                  UUID ownerId, AssetKind kind, UUID assetId, Runnable archiveWrite) {
                assertThat(ownerId).isEqualTo(owner);
                assertThat(kind).isEqualTo(AssetKind.AGENT);
                archiveWrite.run();
              }

              @Override
              public void disableAccount(UUID userId, Runnable disableWrite) {
                throw new UnsupportedOperationException();
              }

              @Override
              public <T> T updateAgentDelegations(
                  UUID ownerId,
                  UUID parentAgentId,
                  List<UUID> removedSubagentIds,
                  Supplier<T> updateWrite) {
                assertThat(ownerId).isEqualTo(owner);
                assertThat(repository.getById(ownerId, parentAgentId).subagentIds())
                    .containsExactlyElementsOf(removedSubagentIds);
                revokedDelegations = List.copyOf(removedSubagentIds);
                return updateWrite.get();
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
            service,
            repository,
            new AgentAccessQuery(jdbcClient),
            jdbcClient,
            JsonMapper.builder().build());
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

    service.archiveAgent(owner, "shared", edited.getVersion());
    assertThat(service.sharedProjections(keys)).isEmpty();
    assertThrows(DomainException.class, () -> adapter.readDefault(edited.getId(), owner));
    assertThrows(
        DomainException.class, () -> adapter.readOwnerRevisionDriver(edited.getId(), owner));
    assertThrows(
        DomainException.class,
        () -> service.resolveSnapshot(edited.getId(), owner, edited.getVersion() + 1));
    assertThat(service.listAgents(owner)).extracting(dto -> dto.isArchived()).containsExactly(true);
    assertThrows(
        DomainException.class, () -> service.deleteAgent(owner, "shared", edited.getVersion()));
    service.deleteAgent(owner, "shared", edited.getVersion() + 1);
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
            service,
            repository,
            new AgentAccessQuery(jdbcClient),
            jdbcClient,
            JsonMapper.builder().build());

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

  /** The archived row still participates in ownership and version checks. */
  @Test
  void restoresOnlyOwnedAgentAtCurrentVersion() {
    var agent = service.createAgent(owner, local("restore-me", "pi", null, List.of()));
    service.archiveAgent(owner, "restore-me", agent.getVersion());

    DomainException stale =
        assertThrows(DomainException.class, () -> service.restoreAgent(owner, agent.getId(), 0));
    assertThat(stale.expectedVersion()).isEqualTo(0L);
    assertThat(stale.actualVersion()).isEqualTo(1L);
    assertThrows(
        DomainException.class,
        () -> service.restoreAgent(otherOwner, agent.getId(), agent.getVersion() + 1));

    var restored = service.restoreAgent(owner, agent.getId(), agent.getVersion() + 1);
    assertThat(restored.isArchived()).isFalse();
    assertThat(restored.getVersion()).isEqualTo(2L);
    assertThat(restored.getSharedSpaceCount()).isZero();
    assertThat(repository.getById(owner, agent.getId()).archived()).isFalse();
    assertThat(repository.getById(otherOwner, agent.getId())).isNull();
    assertThrows(
        DomainException.class,
        () -> service.restoreAgent(owner, agent.getId(), restored.getVersion()));
  }

  @Test
  void removingSubagentEdgeUsesProductRevocationBoundaryBeforeMutation() {
    var child = service.createAgent(owner, local("child", "pi", null, List.of()));
    UUID modelId = insertBuiltinModel();
    AgentCreateDTO parentInput = new AgentCreateDTO();
    parentInput.setName("parent");
    parentInput.setDriver(BuiltinExecution.DRIVER);
    parentInput.setDefaultModelId(modelId);
    parentInput.setVariant("default");
    parentInput.setTools(List.of());
    parentInput.setSkills(List.of());
    parentInput.setSubagentIds(List.of(child.getId()));
    var parent = service.createAgent(owner, parentInput);
    AgentUpdateDTO update = new AgentUpdateDTO();
    update.setExpectedVersion(parent.getVersion());
    update.setDriver(BuiltinExecution.DRIVER);
    update.setDefaultModelId(modelId);
    update.setVariant("default");
    update.setTools(List.of());
    update.setSkills(List.of());
    update.setSubagentIds(List.of());

    var result = service.updateAgent(owner, "parent", update);

    assertThat(revokedDelegations).containsExactly(child.getId());
    assertThat(result.getSubagentIds()).isEmpty();
    assertThat(result.getVersion()).isEqualTo(parent.getVersion() + 1);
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

    service.archiveAgent(owner, "parent", parent.getVersion());
    service.archiveAgent(owner, "target", target.getVersion());
    DomainException conflict =
        assertThrows(
            DomainException.class,
            () -> service.deleteAgent(owner, "target", target.getVersion() + 1));
    assertThat(conflict.code()).hasToString("IN_USE");

    service.deleteAgent(owner, "parent", parent.getVersion() + 1);
    service.deleteAgent(owner, "target", target.getVersion() + 1);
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
