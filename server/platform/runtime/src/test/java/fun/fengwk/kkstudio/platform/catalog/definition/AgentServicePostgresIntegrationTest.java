package fun.fengwk.kkstudio.platform.catalog.definition;

import static fun.fengwk.kkstudio.platform.testing.TestDirectTools.noPlugins;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.catalog.SkillTestData;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.model.ModelTestData;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillLibraryChanged;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentChangeNotifier;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** PostgreSQL service checks for LocalAgent constraints, owner isolation and archive lifecycle. */
class AgentServicePostgresIntegrationTest {
  private static JdbcClient jdbcClient;
  private static CountingJdbcTemplate jdbcTemplate;
  private static DataSourceTransactionManager transactionManager;
  private static TransactionTemplate tx;
  private Long owner;
  private Long otherOwner;
  private Long ownerEnvironment;
  private Long otherOwnerEnvironment;
  private AgentRepository repository;
  private AgentService service;
  private List<Long> revokedDelegations;
  private List<SkillLibraryChanged> skillChanges;

  @BeforeAll
  static void beforeAll() {
    SimpleDriverDataSource dataSource =
        new SimpleDriverDataSource(
            new Driver(),
            PostgresSchemaSupport.POSTGRES.getJdbcUrl(),
            PostgresSchemaSupport.POSTGRES.getUsername(),
            PostgresSchemaSupport.POSTGRES.getPassword());
    jdbcTemplate = new CountingJdbcTemplate(dataSource);
    jdbcClient = JdbcClient.create(jdbcTemplate);
    transactionManager = new DataSourceTransactionManager(dataSource);
    tx = new TransactionTemplate(transactionManager);
  }

  @BeforeEach
  void setUp() throws SQLException {
    try (Connection conn = PostgresSchemaSupport.newConnection()) {
      PostgresSchemaSupport.resetDatabase(conn);
      PostgresSchemaSupport.applyBaseline(conn);
    }
    owner = TestIds.next();
    otherOwner = TestIds.next();
    insertUser(owner, "owner" + owner);
    insertUser(otherOwner, "other" + otherOwner);
    ownerEnvironment = insertEnvironment(owner, "owner-env");
    otherOwnerEnvironment = insertEnvironment(otherOwner, "other-env");
    revokedDelegations = List.of();
    skillChanges = new ArrayList<>();
    repository = new AgentRepository(jdbcClient);
    ObjectMapper mapper = JsonMapper.builder().build();
    service =
        new AgentService(
            repository,
            new AgentReferenceResolver(repository),
            new ModelRepository(jdbcClient),
            new ModelRuntimeConfigParser(mapper),
            new AgentConfigValidator(
                new HarnessCatalog(List.of()), noPlugins(new HarnessCatalog(List.of()))),
            new AgentAccessQuery(jdbcClient),
            mock(SharedAssetUsageQuery.class),
            new EnvironmentRepository(jdbcClient, mock(EnvironmentChangeNotifier.class)),
            new EnvironmentRegistry(
                jdbcClient,
                TestIds.key(1),
                Clock.systemUTC(),
                transactionManager,
                mock(EnvironmentChangeNotifier.class),
                mock(StudioUserLock.class)),
            (ApplicationEventPublisher)
                event -> {
                  if (event instanceof PlatformAccessRevokedEvent.AssetUnavailable unavailable) {
                    assertThat(unavailable.ownerId()).isEqualTo(owner);
                    assertThat(unavailable.type()).isEqualTo(AssetType.AGENT);
                  } else if (event
                      instanceof PlatformAccessRevokedEvent.AgentDelegationRemoved delegation) {
                    assertThat(delegation.ownerId()).isEqualTo(owner);
                    revokedDelegations = List.copyOf(delegation.removedSubagentIds());
                  } else if (event instanceof SkillLibraryChanged changed) {
                    skillChanges.add(changed);
                  }
                },
            TestIds.generator());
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
        () -> service.resolveRuntime(edited.getId(), otherOwner, edited.getVersion(), null));

    var snapshot = service.resolveRuntime(edited.getId(), owner, edited.getVersion(), null);
    assertThat(snapshot.ownerId()).isEqualTo(owner);
    assertThat(snapshot.agent().version()).isEqualTo(edited.getVersion());
    assertThat(((AgentConfig.Local) snapshot.agent().config()).environmentId())
        .isEqualTo(ownerEnvironment);
    assertThat(((AgentConfig.Local) snapshot.agent().config()).runtime()).isEqualTo("claude");
    var keys = List.of(new AgentSharedProjection.Key(owner, edited.getId()));
    assertThat(service.sharedProjections(keys))
        .extracting(AgentSharedProjection::runtime)
        .containsExactly("claude");

    var reader = new AgentRuntimeReader(service, repository, new AgentAccessQuery(jdbcClient));
    var frozen = reader.resolve(edited.getId(), null);
    var current = reader.readCurrent(edited.getId(), owner, null);
    var agentOnly = reader.readCurrentAgent(edited.getId(), owner);
    assertThat(current.agent().version()).isEqualTo(edited.getVersion());
    assertThat(current.driverId()).isEqualTo("local");
    assertThat(agentOnly.agentId()).isEqualTo(edited.getId());
    assertThat(agentOnly.ownerId()).isEqualTo(owner);
    assertThrows(DomainException.class, () -> reader.readCurrent(edited.getId(), otherOwner, null));
    assertThrows(DomainException.class, () -> reader.readCurrentAgent(edited.getId(), otherOwner));
    assertThat(frozen.agentId()).isEqualTo(edited.getId());
    assertThat(frozen.ownerId()).isEqualTo(owner);
    assertThat(frozen.agent().version()).isEqualTo(edited.getVersion());
    assertThat(frozen.driverId()).isEqualTo("local");
    assertThat(((AgentConfig.Local) frozen.agent().config()).runtime()).isEqualTo("claude");
    assertThat(((AgentConfig.Local) frozen.agent().config()).environmentId())
        .isEqualTo(ownerEnvironment);
    assertThat(frozen.subagents()).isEmpty();

    tx.executeWithoutResult(
        status -> service.deleteAgent(owner, mine.getId(), edited.getVersion()));
    assertThat(service.sharedProjections(keys)).isEmpty();
    assertThrows(DomainException.class, () -> reader.readCurrent(edited.getId(), owner, null));
    assertThrows(DomainException.class, () -> reader.readCurrentAgent(edited.getId(), owner));
    assertThrows(
        DomainException.class,
        () -> service.resolveRuntime(edited.getId(), owner, edited.getVersion(), null));
    assertThat(service.listAgents(owner)).isEmpty();
    assertThrows(
        DomainException.class,
        () ->
            tx.executeWithoutResult(
                status -> service.deleteAgent(owner, mine.getId(), edited.getVersion())));
  }

  @Test
  void sharedProjectionsKeepAuthorizedOrderAndUseTwoQueriesForTwoThousandAgents() {
    jdbcClient
        .sql(
            """
        insert into agent(id, owner_user_id, name, driver, environment_id, runtime)
        select 100000 + n, :owner, 'local-' || n, 'local', :environment, 'claude'
        from generate_series(1, 1998) as n
        """)
        .param("owner", owner)
        .param("environment", ownerEnvironment)
        .update();
    Long shared =
        service
            .createAgent(
                otherOwner, local(otherOwnerEnvironment, "a-shared", "pi", null, List.of()))
            .getId();
    Long unshared =
        service
            .createAgent(
                otherOwner, local(otherOwnerEnvironment, "b-private", "pi", null, List.of()))
            .getId();
    Long builtin = TestIds.next();
    Long model = insertModel(owner, insertProvider(owner, "provider"), "model");
    jdbcClient
        .sql(
            """
        insert into agent(id, owner_user_id, name, driver, default_model_id)
        values (:id, :owner, 'z-builtin', 'builtin', :model)
        """)
        .param("id", builtin)
        .param("owner", owner)
        .param("model", model)
        .update();
    jdbcClient
        .sql(
            """
        insert into environment_connection(environment_id, cluster_node_id, lease_token,
          daemon_instance_id, route_generation, daemon_public_key, status, last_seen_at,
          lease_until, owner_authorization_epoch)
        select e.id, gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), gen_random_uuid(),
          decode(repeat('01', 32), 'hex'), 'READY', now(), now() + interval '1 hour',
          u.authorization_epoch
        from environment e join studio_user u on u.id = e.owner_user_id where e.id = :environment
        """)
        .param("environment", otherOwnerEnvironment)
        .update();

    // This layer receives pre-authorized keys: one shared Agent, but no private peer Agent.
    var candidates = new SpaceDirectoryInputs(jdbcClient).agentCandidates(owner, List.of(shared));
    assertThat(candidates).hasSize(2000);
    var keys = new ArrayList<>(candidates);
    keys.add(new AgentSharedProjection.Key(owner, unshared));

    jdbcTemplate.queries.set(0);
    var result = service.sharedProjections(keys);
    assertThat(jdbcTemplate.queries.get()).isEqualTo(2);
    assertThat(
            result.stream()
                .map(agent -> new AgentSharedProjection.Key(agent.ownerId(), agent.id())))
        .containsExactlyElementsOf(candidates);
    assertThat(result.getFirst().id()).isEqualTo(shared);
    assertThat(result.getFirst().environmentReady()).isTrue();
    assertThat(result.subList(1, 1999))
        .allSatisfy(
            agent -> {
              assertThat(agent.environmentId()).isEqualTo(ownerEnvironment);
              assertThat(agent.environmentReady()).isFalse();
            });
    assertThat(result.getLast().id()).isEqualTo(builtin);
    assertThat(result.getLast().environmentId()).isNull();
    assertThat(result.getLast().environmentReady()).isNull();

    jdbcTemplate.queries.set(0);
    assertThat(service.sharedProjections(List.of(new AgentSharedProjection.Key(owner, builtin))))
        .containsExactly(result.getLast());
    assertThat(jdbcTemplate.queries.get()).isEqualTo(1);
  }

  @Test
  void localRejectsEvenSameEnvironmentSubagent() {
    var child = service.createAgent(owner, local("child", "pi", null, List.of()));
    var parent = local("parent", "pi", null, List.of());
    parent.setSubagentIds(List.of(child.getId()));
    assertThatThrownBy(() -> service.createAgent(owner, parent))
        .isInstanceOf(DomainException.class)
        .hasMessageContaining("local Agent cannot define builtin fields");
  }

  @Test
  void personalListBatchesOrderedReferences() {
    var empty = service.createAgent(owner, local("empty", "pi", null, List.of())).getId();
    jdbcTemplate.queries.set(0);
    assertThat(repository.listAll(owner)).hasSize(1);
    assertThat(jdbcTemplate.queries.get()).isEqualTo(3);
    Long a = insertSkill(owner, "a");
    Long b = insertSkill(owner, "b");
    var skilled = service.createAgent(owner, localWithSkills("claude", List.of(b, a))).getId();
    var parent = createBuiltinParent("parent", insertBuiltinModel(), List.of(skilled, empty));
    jdbcTemplate.queries.set(0);
    var rows = repository.listAll(owner);
    assertThat(jdbcTemplate.queries.get()).isEqualTo(3);
    assertThat(rows)
        .hasSize(3)
        .allSatisfy(
            row -> {
              assertThat(row.skillIds())
                  .isEqualTo(row.id().equals(skilled) ? List.of(b, a) : List.of());
              assertThat(row.skillNames())
                  .isEqualTo(row.id().equals(skilled) ? List.of("b", "a") : List.of());
              assertThat(row.subagentIds())
                  .isEqualTo(
                      row.id().equals(parent.getId())
                          ? List.of(skilled, empty).stream().sorted().toList()
                          : List.of());
            });
  }

  @Test
  void rejectsDeletedSubagentWhenResolvingRuntime() {
    var child = service.createAgent(owner, local("child-for-runtime", "pi", null, List.of()));
    var parent =
        createBuiltinParent("parent-for-runtime", insertBuiltinModel(), List.of(child.getId()));
    jdbcClient
        .sql("update agent set deleted_at=current_timestamp where id=:id")
        .param("id", child.getId())
        .update();

    for (var read : runtimeReads(parent)) {
      assertThatThrownBy(() -> tx.execute(status -> read.get()))
          .isInstanceOf(DomainException.class)
          .hasMessageContaining("agent not found");
    }
  }

  @Test
  void runtimeSubagentQueriesDoNotGrowWithChildrenAndPreserveIdOrder() {
    Long modelId = insertBuiltinModel();
    List<AgentRuntime.SubagentRuntime> expected = new ArrayList<>();
    for (int i = 10; i > 0; i--) {
      var input = local("child-" + i, "pi", null, List.of());
      input.setDescription("description-" + i);
      var child = service.createAgent(owner, input);
      expected.add(
          new AgentRuntime.SubagentRuntime(
              child.getId(), child.getName(), child.getDescription(), ownerEnvironment));
    }
    var one = createBuiltinParent("one-child", modelId, List.of(expected.getFirst().id()));
    var many =
        createBuiltinParent(
            "many-children",
            modelId,
            expected.reversed().stream().map(AgentRuntime.SubagentRuntime::id).toList());
    var oneCounts = countRuntimeReads(one, List.of(expected.getFirst()));
    assertThat(countRuntimeReads(many, expected)).isEqualTo(oneCounts);
  }

  private List<Integer> countRuntimeReads(
      AgentDTO parent, List<AgentRuntime.SubagentRuntime> expected) {
    return runtimeReads(parent).stream()
        .map(
            read ->
                tx.execute(
                    status -> {
                      jdbcTemplate.queries.set(0);
                      assertThat(read.get().subagents()).containsExactlyElementsOf(expected);
                      int count = jdbcTemplate.queries.get();
                      assertThat(count).isPositive();
                      return count;
                    }))
        .toList();
  }

  private List<Supplier<AgentRuntime>> runtimeReads(AgentDTO parent) {
    var reader = new AgentRuntimeReader(service, repository, new AgentAccessQuery(jdbcClient));
    return List.of(
        () -> reader.resolve(parent.getId(), null),
        () -> reader.readCurrent(parent.getId(), owner, null),
        () -> reader.readCurrentAgent(parent.getId(), owner));
  }

  private AgentDTO createBuiltinParent(String name, Long modelId, List<Long> children) {
    var parent = new AgentCreateDTO();
    parent.setName(name);
    parent.setDriver(BuiltinExecution.DRIVER);
    parent.setDefaultModelId(modelId);
    parent.setVariant("default");
    parent.setTools(List.of());
    parent.setSkillIds(List.of());
    parent.setSubagentIds(children);
    return service.createAgent(owner, parent);
  }

  @Test
  void localOverrideStaysSeparateFromTheAgentConfiguration() {
    AgentCreateDTO input = local("local-override", "claude", null, List.of());
    input.setModel("default-model");
    input.setEffort("medium");
    var created = service.createAgent(owner, input);
    var reader = new AgentRuntimeReader(service, repository, new AgentAccessQuery(jdbcClient));

    // A message carries the override while a later compaction reads the Agent without it. Both
    // must see the same configuration, otherwise the native session looks changed.
    var withoutOverride = reader.resolve(created.getId(), owner, created.getVersion(), null);
    for (String settings : List.of("{\"model\":\"request-model\"}", "{\"effort\":\"high\"}")) {
      ExecutionSelection override = new ExecutionSelection("local", settings);
      var resolved = reader.resolve(created.getId(), owner, created.getVersion(), override);
      assertThat(resolved.agent()).isEqualTo(withoutOverride.agent());
      assertThat(((AgentConfig.Local) resolved.agent().config()).model())
          .isEqualTo("default-model");
      assertThat(((AgentConfig.Local) resolved.agent().config()).effort()).isEqualTo("medium");
      assertThat(resolved.executionOverride()).isEqualTo(override);
    }
    for (String invalid : List.of("{}", "{\"model\":\" \"}", "{\"runtime\":\"codex\"}")) {
      assertThrows(
          DomainException.class,
          () ->
              reader.resolve(
                  created.getId(),
                  owner,
                  created.getVersion(),
                  new ExecutionSelection("local", invalid)));
    }

    assertThat(((AgentConfig.Local) repository.getById(owner, created.getId()).config()).model())
        .isEqualTo("default-model");
    assertThat(((AgentConfig.Local) repository.getById(owner, created.getId()).config()).effort())
        .isEqualTo("medium");
    assertThrows(
        DomainException.class,
        () ->
            service.resolveRuntime(
                created.getId(),
                owner,
                created.getVersion(),
                BuiltinExecution.of(TestIds.next(), null)));
  }

  @Test
  void modelNamesWithColonsResolveByIdAndSurviveRename() {
    Long providerId = insertProvider(owner, "colon-provider");
    Long defaultModelId = insertModel(owner, providerId, "llama3:8b");
    Long overrideModelId = insertModel(owner, providerId, "qwen:7b");
    AgentCreateDTO input = new AgentCreateDTO();
    input.setName("colon-model-agent");
    input.setDriver(BuiltinExecution.DRIVER);
    input.setDefaultModelId(defaultModelId);
    input.setVariant("default");
    input.setSystemPrompt("system");
    input.setTools(List.of());
    input.setSkillIds(List.of());
    input.setSubagentIds(List.of());
    var created = service.createAgent(owner, input);

    AgentRuntime byDefault =
        tx.execute(status -> service.resolveCurrentRuntime(created.getId(), owner, null));
    assertThat(byDefault.model().id()).isEqualTo(defaultModelId);
    assertThat(byDefault.model().name()).isEqualTo("llama3:8b");

    ExecutionSelection override = BuiltinExecution.of(overrideModelId, "default");
    AgentRuntime byOverride =
        tx.execute(status -> service.resolveCurrentRuntime(created.getId(), owner, override));
    assertThat(byOverride.model().id()).isEqualTo(overrideModelId);
    assertThat(byOverride.model().name()).isEqualTo("qwen:7b");

    jdbcClient
        .sql("update model set name = 'llama3:8b-renamed', version = version + 1 where id = :id")
        .param("id", defaultModelId)
        .update();
    AgentRuntime renamed =
        tx.execute(status -> service.resolveCurrentRuntime(created.getId(), owner, null));
    assertThat(renamed.model().id()).isEqualTo(defaultModelId);
    assertThat(renamed.model().name()).isEqualTo("llama3:8b-renamed");
    AgentRuntime stillOverridden =
        tx.execute(status -> service.resolveCurrentRuntime(created.getId(), owner, override));
    assertThat(stillOverridden.model().id()).isEqualTo(overrideModelId);
    assertThat(stillOverridden.model().name()).isEqualTo("qwen:7b");
  }

  /** Soft-deleting a referenced Agent releases its active name, model reference, and subagents. */
  @Test
  void softDeleteReleasesActiveNameModelAndOutgoingSubagents() {
    Long modelId = insertBuiltinModel();
    var child = service.createAgent(owner, local("child-for-soft-delete", "pi", null, List.of()));
    AgentCreateDTO parentInput = new AgentCreateDTO();
    parentInput.setName("reusable-agent");
    parentInput.setDriver(BuiltinExecution.DRIVER);
    parentInput.setDefaultModelId(modelId);
    parentInput.setVariant("default");
    parentInput.setTools(List.of());
    parentInput.setSkillIds(List.of());
    parentInput.setSubagentIds(List.of(child.getId()));
    var parent = service.createAgent(owner, parentInput);
    Long spaceId = TestIds.next();
    Long envId = TestIds.next();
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
                + "time_zone,owner_user_id,version,target_kind,agent_id,"
                + "environment_id,workspace_mode,cwd) values (:id,:space,'daily','ping',false,"
                + "'{\"type\":\"REPEAT\",\"frequency\":\"DAILY\",\"time\":\"09:00\"}'::jsonb,"
                + "'UTC',:owner,1,'NEW_SESSION',:agent,:env,'EXISTING','/work')")
        .param("id", TestIds.next())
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
    assertThat(((AgentConfig.Builtin) deletedRow.config()).defaultModelId()).isNull();
    // Outgoing subagent edge was cleared so child can now be deleted too.
    tx.executeWithoutResult(
        status -> service.deleteAgent(owner, child.getId(), child.getVersion()));
    assertThat(repository.getById(owner, child.getId())).isNull();
    // Active name was released so a new Agent with the same name can be created immediately.
    var recreated = service.createAgent(owner, local("reusable-agent", "pi", null, List.of()));
    assertThat(recreated.getId()).isNotEqualTo(parent.getId());
  }

  @Test
  void rejectsAmbiguousSubagentNamesAndPreservesQualifiedIdentities() {
    Long secondEnvironment = TestIds.next();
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
    parent.setSkillIds(List.of());
    parent.setSubagentIds(List.of(first.getId(), second.getId()));
    assertThatThrownBy(() -> service.createAgent(owner, parent))
        .isInstanceOf(DomainException.class)
        .hasMessageContaining("Subagent names must be unique");
    jdbcClient
        .sql("update agent set name='claude' where id=:id")
        .param("id", second.getId())
        .update();
    var created = service.createAgent(owner, parent);
    jdbcClient
        .sql("update agent set name='renamed-pi' where id=:id")
        .param("id", first.getId())
        .update();
    assertThat(listedAgent(created.getId()).getSubagentIds())
        .containsExactlyInAnyOrder(first.getId(), second.getId());
    jdbcClient
        .sql("update agent set name='Ｒｅｎａｍｅｄ－ｐｉ' where id=:id")
        .param("id", second.getId())
        .update();
    assertThatThrownBy(
            () -> tx.execute(status -> service.resolveCurrentAgent(created.getId(), owner)))
        .isInstanceOf(DomainException.class)
        .hasMessageContaining("Subagent names must be unique");
  }

  // 测试意图：子 Agent 按 id 引用，含 ':' 或 '@' 的合法 Agent 名在保存后能经运行入口解析。
  @Test
  void subagentNamesWithSeparatorsResolveThroughCurrentRuntime() {
    var colonChild = service.createAgent(owner, local("team:reviewer", "pi", null, List.of()));
    var atChild = service.createAgent(owner, local("ops@reviewer", "pi", null, List.of()));
    AgentCreateDTO parentInput = new AgentCreateDTO();
    parentInput.setName("parent-with-separator-subagents");
    parentInput.setDriver(BuiltinExecution.DRIVER);
    parentInput.setDefaultModelId(insertBuiltinModel());
    parentInput.setVariant("default");
    parentInput.setTools(List.of());
    parentInput.setSkillIds(List.of());
    parentInput.setSubagentIds(List.of(colonChild.getId(), atChild.getId()));
    var parent = service.createAgent(owner, parentInput);

    AgentRuntime runtime =
        tx.execute(status -> service.resolveCurrentRuntime(parent.getId(), owner, null));

    assertThat(runtime.subagents())
        .extracting(AgentRuntime.SubagentRuntime::name)
        .containsExactlyInAnyOrder("team:reviewer", "ops@reviewer");
    assertThat(runtime.ownerId()).isEqualTo(owner);
  }

  @Test
  void updatesOnlyChangedDelegationEdgesAndRevokesOnlyRemovedEdges() {
    var child = service.createAgent(owner, local("child", "pi", null, List.of()));
    var retained = service.createAgent(owner, local("retained", "pi", null, List.of()));
    var added = service.createAgent(owner, local("added", "pi", null, List.of()));
    Long modelId = insertBuiltinModel();
    AgentCreateDTO parentInput = new AgentCreateDTO();
    parentInput.setName("parent");
    parentInput.setDriver(BuiltinExecution.DRIVER);
    parentInput.setDefaultModelId(modelId);
    parentInput.setVariant("default");
    parentInput.setTools(List.of());
    parentInput.setSkillIds(List.of());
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
    update.setSkillIds(List.of());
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
    var current = tx.execute(status -> service.resolveCurrentAgent(parent.getId(), owner));
    assertThat(current.subagents())
        .extracting(AgentRuntime.SubagentRuntime::id)
        .containsExactly(retained.getId(), added.getId());
    assertThatThrownBy(
            () ->
                tx.execute(
                    status ->
                        service.resolveRuntime(parent.getId(), owner, edited.getVersion(), null)))
        .isInstanceOfSatisfying(
            DomainException.class,
            error -> assertThat(error.code()).isEqualTo(DomainErrorCode.VERSION_CONFLICT));
    assertThat(result.getSubagentIds()).containsExactlyInAnyOrder(retained.getId(), added.getId());
    assertThat(result.getVersion()).isEqualTo(edited.getVersion() + 1);
    assertThat(delegationRow(parent.getId(), retained.getId())).isEqualTo(originalRetainedRow);
  }

  private String delegationRow(Long parent, Long child) {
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
    Long review = insertSkill(owner, "review");
    for (String runtime : List.of("codebuddy", "devin")) {
      assertImportAndApplicationReject(
          localWithSkills(runtime, List.of(review)), List.of("review"));
      AgentCreateDTO projectSkills = local(runtime + "-project", runtime, null, List.of());
      projectSkills.setUseProjectSkills(true);
      assertImportAndApplicationReject(projectSkills);
    }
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
    Long review = insertSkill(owner, "review");
    for (String runtime : runtimes) {
      AgentCreateDTO dto = localWithSkills(runtime, List.of(review));
      if ("codebuddy".equals(runtime) || "devin".equals(runtime)) {
        assertThrows(DomainException.class, () -> service.createAgent(owner, dto));
        dto.setSkillIds(List.of());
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
            ((AgentConfig.Local)
                    service
                        .resolveRuntime(retained.getId(), owner, retained.getVersion(), null)
                        .agent()
                        .config())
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
    Long reboundEnvironment = insertEnvironment(owner, "rebound-env");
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
  void skillSelectionIsOrderedRelationalAndReplacedOnUpdate() {
    Long review = insertSkill(owner, "review");
    Long git = insertSkill(owner, "Git Helper");
    Long draw = insertSkill(owner, "制图");
    AgentCreateDTO input = localWithSkills("claude", List.of(draw, review, git));
    input.setUseProjectSkills(true);
    var created = service.createAgent(owner, input);

    assertThat(created.getSkillIds()).containsExactly(draw, review, git);
    assertThat(created.isUseProjectSkills()).isTrue();
    assertThat(repository.getById(owner, created.getId()).skillNames())
        .containsExactly("制图", "review", "Git Helper");
    assertThat(skillPositions(created.getId())).containsExactly(0, 1, 2);
    assertThat(
            jdbcClient
                .sql("select cardinality(tools) from agent where id=:id")
                .param("id", created.getId())
                .query(Integer.class)
                .single())
        .isZero();
    assertThat(
            jdbcClient
                .sql("select use_project_skills from agent where id=:id")
                .param("id", created.getId())
                .query(Boolean.class)
                .single())
        .isTrue();

    AgentUpdateDTO update = localUpdate(created, List.of(git, draw));
    var edited = tx.execute(status -> service.updateAgent(owner, created.getId(), update));
    assertThat(edited.getSkillIds()).containsExactly(git, draw);
    assertThat(skillChanges).containsExactly(new SkillLibraryChanged(owner, false));
    assertThat(edited.isUseProjectSkills()).isFalse();
    assertThat(skillPositions(created.getId())).containsExactly(0, 1);

    // Reordering or saving the same selection leaves the set of selected skills unchanged.
    var reordered =
        tx.execute(
            status ->
                service.updateAgent(
                    owner, created.getId(), localUpdate(edited, List.of(draw, git))));
    assertThat(reordered.getSkillIds()).containsExactly(draw, git);
    assertThat(skillChanges).hasSize(1);

    var cleared =
        tx.execute(
            status ->
                service.updateAgent(owner, created.getId(), localUpdate(reordered, List.of())));
    assertThat(cleared.getSkillIds()).isEmpty();
    assertThat(skillChanges).hasSize(2);
    assertThat(skillPositions(created.getId())).isEmpty();
  }

  @Test
  void addingASkillDoesNotPublishSkillLibraryChange() {
    Long first = insertSkill(owner, "first");
    Long added = insertSkill(owner, "added");
    var created = service.createAgent(owner, localWithSkills("claude", List.of(first)));
    assertThat(skillChanges).isEmpty();

    tx.executeWithoutResult(
        status ->
            service.updateAgent(
                owner, created.getId(), localUpdate(created, List.of(first, added))));
    assertThat(skillChanges).isEmpty();
  }

  @Test
  void skillsMustExistBelongToTheOwnerAndBeDistinctAndBounded() {
    Long mine = insertSkill(owner, "review");
    Long foreign = insertSkill(otherOwner, "review");
    for (List<Long> invalid :
        List.of(
            List.of(mine, foreign),
            List.of(TestIds.next()),
            List.of(mine, mine),
            Arrays.asList(mine, null),
            Stream.generate(TestIds::next).limit(129).toList())) {
      assertThat(
              assertThrows(
                      DomainException.class,
                      () -> service.createAgent(owner, localWithSkills("claude", invalid)))
                  .code())
          .hasToString("VALIDATION");
    }
    assertThat(service.listAgents(owner)).isEmpty();

    var created = service.createAgent(owner, localWithSkills("claude", List.of(mine)));
    assertThrows(
        DomainException.class,
        () ->
            tx.execute(
                status ->
                    service.updateAgent(
                        owner, created.getId(), localUpdate(created, List.of(foreign)))));
    var unchanged = listedAgent(created.getId());
    assertThat(unchanged.getSkillIds()).containsExactly(mine);
    assertThat(unchanged.getVersion()).isEqualTo(created.getVersion());

    List<Long> boundary = new ArrayList<>();
    for (int index = 0; index < 128; index++) {
      boundary.add(insertSkill(owner, "skill-" + index));
    }
    var full =
        tx.execute(
            status -> service.updateAgent(owner, created.getId(), localUpdate(created, boundary)));
    assertThat(full.getSkillIds()).containsExactlyElementsOf(boundary);
  }

  @Test
  void physicalAndSoftDeletionReleaseSkillSelections() {
    Long skill = insertSkill(owner, "review");
    var physical = service.createAgent(owner, localWithSkills("claude", List.of(skill)));
    tx.executeWithoutResult(
        status -> service.deleteAgent(owner, physical.getId(), physical.getVersion()));
    assertThat(repository.getById(owner, physical.getId())).isNull();
    assertThat(skillPositions(physical.getId())).isEmpty();

    var soft = service.createAgent(owner, localWithSkills("claude", List.of(skill)));
    // Any restricting reference makes the physical delete fall back to soft deletion.
    jdbcClient
        .sql(
            "create table agent_history_reference(agent_id bigint references agent(id) on delete"
                + " restrict)")
        .update();
    jdbcClient
        .sql("insert into agent_history_reference values (:id)")
        .param("id", soft.getId())
        .update();
    tx.executeWithoutResult(status -> service.deleteAgent(owner, soft.getId(), soft.getVersion()));
    assertThat(repository.getById(owner, soft.getId()).deleted()).isTrue();
    assertThat(skillPositions(soft.getId())).isEmpty();
  }

  @Test
  void agentUpdateSerializesWithSkillRemovalWithoutDeadlock() throws Exception {
    Long removed = insertSkill(owner, "removed");
    Long kept = insertSkill(owner, "kept");
    var agent = service.createAgent(owner, localWithSkills("claude", List.of(removed, kept)));
    CountDownLatch agentLocked = new CountDownLatch(1);
    AtomicInteger updaterPid = new AtomicInteger();
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<?> update =
          executor.submit(
              () -> {
                assertThat(agentLocked.await(10, TimeUnit.SECONDS)).isTrue();
                tx.executeWithoutResult(
                    status -> {
                      updaterPid.set(backendPid());
                      service.updateAgent(
                          owner, agent.getId(), localUpdate(agent, List.of(kept, removed)));
                    });
                return null;
              });
      // The library locks referencing Agents before the skill, matching Agent updates.
      tx.executeWithoutResult(
          status -> {
            repository.getByIdForUpdate(owner, agent.getId());
            agentLocked.countDown();
            awaitBlocked(updaterPid, backendPid());
            jdbcClient
                .sql("select id from skill where id=:id for update")
                .param("id", removed)
                .query(Long.class)
                .single();
            jdbcClient
                .sql("delete from agent_skill where skill_id=:id")
                .param("id", removed)
                .update();
            jdbcClient
                .sql("update agent set version=version+1 where id=:id")
                .param("id", agent.getId())
                .update();
            jdbcClient.sql("delete from skill where id=:id").param("id", removed).update();
          });
      assertThatThrownBy(() -> update.get(10, TimeUnit.SECONDS))
          .cause()
          .isInstanceOfSatisfying(
              DomainException.class,
              error -> assertThat(error.code()).hasToString("VERSION_CONFLICT"));
    }
    var current = listedAgent(agent.getId());
    assertThat(current.getSkillIds()).containsExactly(kept);
    assertThat(current.getVersion()).isEqualTo(agent.getVersion() + 1);
  }

  private AgentDTO listedAgent(Long id) {
    return service.listAgents(owner).stream()
        .filter(agent -> agent.getId().equals(id))
        .findFirst()
        .orElseThrow();
  }

  private int backendPid() {
    return jdbcClient.sql("select pg_backend_pid()").query(Integer.class).single();
  }

  private static void awaitBlocked(AtomicInteger blockedPid, int blockerPid) {
    // Lock state is read on another connection: the blocker's own transaction stays open.
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    try (Connection conn = PostgresSchemaSupport.newConnection();
        var query = conn.prepareStatement("select ? = any(pg_blocking_pids(?))")) {
      while (System.nanoTime() < deadline) {
        query.setInt(1, blockerPid);
        query.setInt(2, blockedPid.get());
        try (var result = query.executeQuery()) {
          if (result.next() && result.getBoolean(1)) {
            return;
          }
        }
        Thread.onSpinWait();
      }
    } catch (SQLException error) {
      throw new IllegalStateException(error);
    }
    throw new AssertionError("Agent update must wait on the Agent row before locking skills");
  }

  private List<Integer> skillPositions(Long agentId) {
    return jdbcClient
        .sql("select position from agent_skill where agent_id=:id order by position")
        .param("id", agentId)
        .query(Integer.class)
        .list();
  }

  private static Long insertSkill(Long ownerId, String name) {
    return SkillTestData.insertSkill(jdbcClient, ownerId, name);
  }

  private AgentUpdateDTO localUpdate(AgentDTO current, List<Long> skillIds) {
    AgentUpdateDTO update = new AgentUpdateDTO();
    update.setExpectedVersion(current.getVersion());
    update.setDriver("local");
    update.setEnvironmentId(ownerEnvironment);
    update.setRuntime(current.getRuntime());
    update.setSkillIds(skillIds);
    return update;
  }

  @Test
  void runtimeCarriesOnlyAgentEnvironmentIdAndBuiltinUsesNull() {
    var local = service.createAgent(owner, local("runtime-env", "claude", null, List.of()));
    var reader = new AgentRuntimeReader(service, repository, new AgentAccessQuery(jdbcClient));
    var localRuntime = reader.resolve(local.getId(), null);
    assertThat(((AgentConfig.Local) localRuntime.agent().config()).environmentId())
        .isEqualTo(ownerEnvironment);

    Long modelId = insertBuiltinModel();
    AgentCreateDTO builtinInput = new AgentCreateDTO();
    builtinInput.setName("runtime-builtin");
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
    var builtinRuntime = reader.resolve(builtin.getId(), null);
    assertThat(builtinRuntime.agent().config()).isInstanceOf(AgentConfig.Builtin.class);
  }

  private void assertImportAndApplicationReject(AgentCreateDTO dto) {
    assertImportAndApplicationReject(dto, List.of());
  }

  private void assertImportAndApplicationReject(AgentCreateDTO dto, List<String> skillNames) {
    DomainException importError =
        assertThrows(
            DomainException.class, () -> service.validateImport(dto.getName(), dto, skillNames));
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
    withNullSubagent.setSubagentIds(Arrays.asList((Long) null));
    assertThrows(DomainException.class, () -> service.createAgent(owner, withNullSubagent));
  }

  @Test
  void mutualExclusionIsSharedByImportCreateAndUpdateAndStoredExecutionReads() {
    var modelId = insertBuiltinModel();
    Long updateTarget =
        service.createAgent(owner, local("update-target", "claude", null, List.of())).getId();
    AgentCreateDTO builtinForeign = local("builtin-with-runtime", "claude", null, List.of());
    builtinForeign.setDriver("builtin");
    builtinForeign.setDefaultModelId(modelId);
    assertSharedConfigRejection(builtinForeign, updateTarget);

    AgentCreateDTO localForeign = local("local-with-model", "claude", null, List.of());
    localForeign.setDefaultModelId(modelId);
    assertSharedConfigRejection(localForeign, updateTarget);

    AgentCreateDTO localTools = local("local-with-tools", "claude", null, List.of());
    localTools.setTools(List.of("read"));
    assertSharedConfigRejection(localTools, updateTarget);

    AgentCreateDTO unknownDriver = local("unknown-driver", "claude", null, List.of());
    unknownDriver.setDriver("other");
    assertSharedConfigRejection(unknownDriver, updateTarget);

    var created =
        service.createAgent(
            owner, local("stored-invalid-runtime", "claude", "general-purpose", List.of()));
    jdbcClient
        .sql("update agent set runtime='codex' where id=:id")
        .param("id", created.getId())
        .update();
    var reader = new AgentRuntimeReader(service, repository, new AgentAccessQuery(jdbcClient));
    assertThatThrownBy(
            () ->
                tx.executeWithoutResult(status -> reader.readCurrentAgent(created.getId(), owner)))
        .isInstanceOf(DomainException.class)
        .hasMessageContaining("nativeAgent is supported only by claude");
    assertThatThrownBy(
            () ->
                tx.executeWithoutResult(status -> reader.readCurrent(created.getId(), owner, null)))
        .isInstanceOf(DomainException.class)
        .hasMessageContaining("nativeAgent is supported only by claude");
  }

  private void assertSharedConfigRejection(AgentCreateDTO dto, Long updateTarget) {
    DomainException importError =
        assertThrows(
            DomainException.class, () -> service.validateImport(dto.getName(), dto, List.of()));
    DomainException createError =
        assertThrows(DomainException.class, () -> service.createAgent(owner, dto));
    var update = new AgentUpdateDTO();
    update.setExpectedVersion(0L);
    update.setDriver(dto.getDriver());
    update.setEnvironmentId(dto.getEnvironmentId());
    update.setRuntime(dto.getRuntime());
    update.setDefaultModelId(dto.getDefaultModelId());
    update.setTools(dto.getTools());
    DomainException updateError =
        assertThrows(DomainException.class, () -> service.updateAgent(owner, updateTarget, update));
    assertThat(createError.getMessage())
        .isEqualTo(importError.getMessage())
        .isEqualTo(updateError.getMessage());
  }

  @Test
  void crossSessionDelegationDefaultsOffAndIsLimitedToEnabledOwnerAndLiveAgent() {
    var access = new AgentAccessQuery(jdbcClient);
    AgentCreateDTO input = local("cross-session", "claude", null, List.of());
    var created = service.createAgent(owner, input);
    assertThat(created.isAllowDelegation()).isFalse();
    assertThat(access.allowsDelegation(owner, created.getId())).isFalse();

    // A database insert omitting the column receives the default-off value.
    Long rawId = TestIds.next();
    jdbcClient
        .sql(
            "insert into agent(id,owner_user_id,name,driver,environment_id,runtime) values(:id,:owner,'raw-default','local',:env,'claude')")
        .param("id", rawId)
        .param("owner", owner)
        .param("env", ownerEnvironment)
        .update();
    assertThat(
            jdbcClient
                .sql("select allow_delegation from agent where id=:id")
                .param("id", rawId)
                .query(Boolean.class)
                .single())
        .isFalse();
    assertThat(access.allowsDelegation(owner, rawId)).isFalse();

    AgentUpdateDTO enable = new AgentUpdateDTO();
    enable.setExpectedVersion(created.getVersion());
    enable.setDriver("local");
    enable.setEnvironmentId(ownerEnvironment);
    enable.setRuntime("claude");
    enable.setAllowDelegation(true);
    var enabled = service.updateAgent(owner, created.getId(), enable);
    assertThat(enabled.isAllowDelegation()).isTrue();
    assertThat(repository.getById(owner, created.getId()).allowDelegation()).isTrue();
    assertThat(access.allowsDelegation(owner, created.getId())).isTrue();
    assertThat(access.allowsDelegation(otherOwner, created.getId())).isFalse();

    // Non-owners cannot enable or alter the flag through the owner-scoped catalog writer.
    AgentUpdateDTO foreignUpdate = new AgentUpdateDTO();
    foreignUpdate.setExpectedVersion(enabled.getVersion());
    foreignUpdate.setDriver("local");
    foreignUpdate.setEnvironmentId(ownerEnvironment);
    foreignUpdate.setRuntime("claude");
    foreignUpdate.setAllowDelegation(false);
    assertThrows(
        DomainException.class,
        () -> service.updateAgent(otherOwner, created.getId(), foreignUpdate));
    assertThat(repository.getById(owner, created.getId()).allowDelegation()).isTrue();

    // Internal subagent edges neither enable nor inherit the cross-session switch.
    Long modelId = insertBuiltinModel();
    AgentCreateDTO parentInput = new AgentCreateDTO();
    parentInput.setName("subagent-parent");
    parentInput.setDriver("builtin");
    parentInput.setDefaultModelId(modelId);
    parentInput.setSubagentIds(List.of(created.getId()));
    var parent = service.createAgent(owner, parentInput);
    assertThat(parent.isAllowDelegation()).isFalse();
    assertThat(access.allowsDelegation(owner, parent.getId())).isFalse();
    assertThat(access.allowsDelegation(owner, created.getId())).isTrue();

    jdbcClient
        .sql("update studio_user set disabled_at=statement_timestamp() where id=:id")
        .param("id", owner)
        .update();
    assertThat(access.allowsDelegation(owner, created.getId())).isFalse();
    jdbcClient
        .sql("update studio_user set disabled_at=null where id=:id")
        .param("id", owner)
        .update();
    assertThat(access.allowsDelegation(owner, created.getId())).isTrue();

    jdbcClient
        .sql("update agent set deleted_at=statement_timestamp(),version=version+1 where id=:id")
        .param("id", created.getId())
        .update();
    assertThat(access.allowsDelegation(owner, created.getId())).isFalse();
  }

  private Long insertBuiltinModel() {
    Long providerId = TestIds.next();
    Long modelId = TestIds.next();
    jdbcClient
        .sql(
            "insert into provider(id,owner_user_id,name,kind) values"
                + " (:id,:owner,'builtin-provider','openai')")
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

  private Long insertProvider(Long ownerId, String name) {
    Long id = TestIds.next();
    jdbcClient
        .sql(
            "insert into provider(id,owner_user_id,name,kind) values"
                + " (:id,:owner,:name,'openai')")
        .param("id", id)
        .param("owner", ownerId)
        .param("name", name)
        .update();
    return id;
  }

  private Long insertModel(Long ownerId, Long providerId, String name) {
    Long id = TestIds.next();
    jdbcClient
        .sql(
            "insert into model(id,owner_user_id,name,kind,provider_id,upstream_model_id,config) values"
                + " (:id,:owner,:name,'MODEL',:provider,'wire-model',cast(:config as jsonb))")
        .param("id", id)
        .param("owner", ownerId)
        .param("name", name)
        .param("provider", providerId)
        .param(
            "config",
            JsonMapper.builder().build().writeValueAsString(ModelTestData.executableConfig()))
        .update();
    return id;
  }

  private Long insertEnvironment(Long ownerId, String name) {
    Long id = TestIds.next();
    jdbcClient
        .sql(
            "insert into environment(id,owner_user_id,name,config) values"
                + " (:id,:owner,:name,'{}'::jsonb)")
        .param("id", id)
        .param("owner", ownerId)
        .param("name", name + "-" + id)
        .update();
    return id;
  }

  private void insertUser(Long id, String username) {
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
      Long environmentId, String name, String runtime, String nativeAgent, List<String> args) {
    AgentCreateDTO dto = new AgentCreateDTO();
    dto.setName(name);
    dto.setDriver("local");
    dto.setEnvironmentId(environmentId);
    dto.setRuntime(runtime);
    dto.setNativeAgent(nativeAgent);
    dto.setLaunchArgs(args);
    return dto;
  }

  private static final class CountingJdbcTemplate extends JdbcTemplate {
    private final AtomicInteger queries = new AtomicInteger();

    CountingJdbcTemplate(SimpleDriverDataSource dataSource) {
      super(dataSource);
    }

    @Override
    public <T> T query(PreparedStatementCreator psc, ResultSetExtractor<T> extractor) {
      queries.incrementAndGet();
      return super.query(psc, extractor);
    }
  }

  private AgentCreateDTO localWithSkills(String runtime, List<Long> skillIds) {
    AgentCreateDTO dto = local(ownerEnvironment, runtime + "-skills", runtime, null, List.of());
    dto.setSkillIds(skillIds);
    return dto;
  }
}
