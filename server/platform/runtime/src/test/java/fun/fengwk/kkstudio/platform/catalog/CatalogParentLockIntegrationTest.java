package fun.fengwk.kkstudio.platform.catalog;

import static fun.fengwk.kkstudio.platform.catalog.model.ModelTestData.executable;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentNameReference;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** 父行锁串行化子行创建与父行删除。 */
class CatalogParentLockIntegrationTest extends PostgresSpringTestSupport {

  @Autowired private ProviderService providerService;
  @Autowired private ModelService modelService;
  @Autowired private AgentService agentService;
  @Autowired private AgentRuntimeReader snapshots;
  @Autowired private ProviderRepository providerRepository;
  @Autowired private ModelRepository modelRepository;
  @Autowired private AgentRepository agentRepository;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private JdbcTemplate jdbc;
  @MockitoBean private SpaceAccess spaceAccess;
  @MockitoBean private HarnessTurnAuthorization harnessTurnAuthorization;
  private Long ownerId;

  @BeforeEach
  void createOwner() {
    ownerId = TestIds.next();
    jdbc.update(
        "insert into user_account (id, username, password_hash, role) values (?, ?, 'test', 'USER')",
        ownerId,
        "catalog-lock-" + ownerId);
  }

  @Test
  void providerDeleteCannotCommitAfterModelCreationHoldingProviderLock() throws Exception {
    String suffix = Long.toString(System.nanoTime());
    ProviderDTO provider =
        providerService.createProvider(ownerId, provider("lock-provider-" + suffix));
    ModelCreateDTO modelCreate = model(provider.getName(), "lock-model-" + suffix);
    ModelDTO model =
        createWhileDeleting(
            "lock table model in share mode",
            () -> modelService.createModel(ownerId, modelCreate),
            () ->
                providerService.deleteProvider(ownerId, provider.getName(), provider.getVersion()));
    assertNotNull(modelRepository.getByName(ownerId, modelCreate.getName()));
    assertNotNull(providerRepository.getByName(ownerId, provider.getName()));
    modelService.deleteModel(ownerId, model.getName(), model.getVersion());
    providerService.deleteProvider(ownerId, provider.getName(), provider.getVersion());
  }

  @Test
  void modelDeleteCannotCommitAfterAgentCreationHoldingModelLock() throws Exception {
    String suffix = Long.toString(System.nanoTime());
    ProviderDTO provider =
        providerService.createProvider(ownerId, provider("lock-agent-provider-" + suffix));
    ModelDTO model =
        modelService.createModel(ownerId, model(provider.getName(), "lock-agent-model-" + suffix));
    AgentCreateDTO agentCreate = agent(model.getName(), "lock-agent-" + suffix);
    AgentDTO createdAgent =
        createWhileDeleting(
            "lock table agent in share mode",
            () -> agentService.createAgent(ownerId, agentCreate),
            () -> modelService.deleteModel(ownerId, model.getName(), model.getVersion()));
    assertNotNull(
        agentRepository.getByReference(
            ownerId, new AgentNameReference(createdAgent.getName(), null)));
    assertNotNull(modelRepository.getByName(ownerId, model.getName()));
    agentService.deleteAgent(ownerId, createdAgent.getId(), createdAgent.getVersion());
    modelService.deleteModel(ownerId, model.getName(), model.getVersion());
    providerService.deleteProvider(ownerId, provider.getName(), provider.getVersion());
  }

  // SHARE 仅挡住子表写入，创建事务尚未执行外键检查时删除就必须等待父行锁。
  private <T> T createWhileDeleting(String childLock, Supplier<T> create, Runnable delete)
      throws Exception {
    var transaction = new TransactionTemplate(transactionManager);
    var creator = new CompletableFuture<Integer>();
    var deleter = new CompletableFuture<Integer>();
    try (var executor = Executors.newFixedThreadPool(2)) {
      var tasks =
          transaction.execute(
              status -> {
                jdbc.execute(childLock);
                int holder = backend();
                Future<T> creation =
                    executor.submit(
                        () ->
                            transaction.execute(
                                tx -> {
                                  creator.complete(backend());
                                  return create.get();
                                }));
                int parentHolder = awaitBlocked(creator, holder);
                Future<?> deletion =
                    executor.submit(
                        () -> {
                          DomainException rejected =
                              assertThrows(
                                  DomainException.class,
                                  () ->
                                      transaction.executeWithoutResult(
                                          tx -> {
                                            deleter.complete(backend());
                                            delete.run();
                                          }));
                          assertEquals(DomainErrorCode.IN_USE, rejected.code());
                        });
                awaitBlocked(deleter, parentHolder);
                return new Tasks<>(creation, deletion);
              });
      T result = tasks.creation().get(5, TimeUnit.SECONDS);
      tasks.deletion().get(5, TimeUnit.SECONDS);
      return result;
    }
  }

  private record Tasks<T>(Future<T> creation, Future<?> deletion) {}

  private int backend() {
    return jdbc.queryForObject("select pg_backend_pid()", Integer.class);
  }

  private int awaitBlocked(CompletableFuture<Integer> pid, int blocker) {
    int waiter = pid.orTimeout(5, TimeUnit.SECONDS).join();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!jdbc.queryForObject(
        "select ? = any(pg_blocking_pids(?))", Boolean.class, blocker, waiter)) {
      assertTrue(
          System.nanoTime() < deadline, "expected backend " + waiter + " blocked by " + blocker);
    }
    return waiter;
  }

  @Test
  void sameModelNameIsScopedToOwner() {
    Long first = ownerId;
    createOwner();
    Long second = ownerId;
    var one = providerService.createProvider(first, provider("first-provider"));
    var two = providerService.createProvider(second, provider("second-provider"));
    var a = modelService.createModel(first, model(one.getName(), "same-model"));
    var b = modelService.createModel(second, model(two.getName(), "same-model"));
    assertEquals(
        List.of(a.getId()), modelService.listModels(first).stream().map(ModelDTO::getId).toList());
    assertEquals(
        List.of(b.getId()), modelService.listModels(second).stream().map(ModelDTO::getId).toList());
  }

  @Test
  void crossReferencedAgentUpdatesUseOneCanonicalLockOrder() throws Exception {
    String suffix = Long.toString(System.nanoTime());
    ProviderDTO provider =
        providerService.createProvider(ownerId, provider("cross-agent-provider-" + suffix));
    ModelDTO model =
        modelService.createModel(ownerId, model(provider.getName(), "cross-agent-model-" + suffix));
    String modelRef = model.getName();
    AgentDTO createdAlpha =
        agentService.createAgent(ownerId, agent(modelRef, "cross-alpha-" + suffix));
    AgentDTO createdOmega =
        agentService.createAgent(ownerId, agent(modelRef, "cross-omega-" + suffix));
    ExecutorService executor = Executors.newFixedThreadPool(2);
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    try {
      Future<AgentDTO> alphaUpdate =
          executor.submit(
              () -> {
                ready.countDown();
                await(start);
                return agentService.updateAgent(
                    ownerId,
                    createdAlpha.getId(),
                    update(createdAlpha, List.of(createdOmega.getName())));
              });
      Future<AgentDTO> omegaUpdate =
          executor.submit(
              () -> {
                ready.countDown();
                await(start);
                return agentService.updateAgent(
                    ownerId,
                    createdOmega.getId(),
                    update(createdOmega, List.of(createdAlpha.getName())));
              });
      assertTrue(ready.await(5, TimeUnit.SECONDS));
      start.countDown();

      AgentDTO alpha = alphaUpdate.get(5, TimeUnit.SECONDS);
      AgentDTO omega = omegaUpdate.get(5, TimeUnit.SECONDS);
      alpha = agentService.updateAgent(ownerId, alpha.getId(), update(alpha, List.of()));
      omega = agentService.updateAgent(ownerId, omega.getId(), update(omega, List.of()));
      agentService.deleteAgent(ownerId, alpha.getId(), alpha.getVersion());
      agentService.deleteAgent(ownerId, omega.getId(), omega.getVersion());
    } finally {
      start.countDown();
      executor.shutdownNow();
    }
    modelService.deleteModel(ownerId, model.getName(), model.getVersion());
    providerService.deleteProvider(ownerId, provider.getName(), provider.getVersion());
  }

  // The old resolver holds the unused default while it waits for M1; the writer then closes the
  // cycle.
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void overrideSnapshotDoesNotHoldTheDefaultWhileGroupWriterHoldsMember(boolean defaultIsGroup)
      throws Exception {
    var provider = providerService.createProvider(ownerId, provider("override-provider"));
    var m1 = modelService.createModel(ownerId, model(provider.getName(), "alpha"));
    var m2 = modelService.createModel(ownerId, model(provider.getName(), "omega"));
    var request = new ModelGroupCreateDTO();
    request.setName("fallback");
    request.setGroup(group(m1.getName(), m2.getName()));
    var group = modelService.createModel(ownerId, request);
    var agentRequest = agent(defaultIsGroup ? group.getName() : m2.getName(), "override-agent");
    if (defaultIsGroup) {
      agentRequest.setVariant(null);
    }
    var agent = agentService.createAgent(ownerId, agentRequest);
    var update = new ModelGroupUpdateDTO();
    update.setName(group.getName());
    update.setExpectedVersion(group.getVersion());
    update.setGroup(group(m2.getName(), m1.getName()));

    var executor = Executors.newSingleThreadExecutor();
    try {
      var tx = new TransactionTemplate(transactionManager);
      var result =
          tx.execute(
              status -> {
                int writerPid = backendPid();
                assertNotNull(modelRepository.getByNameForUpdate(ownerId, m1.getName()));
                var snapshot =
                    executor.submit(
                        () ->
                            tx.execute(
                                read ->
                                    snapshots.resolve(
                                        agent.getId(),
                                        ownerId,
                                        agent.getVersion(),
                                        BuiltinExecution.of(m1.getId(), "default"))));
                awaitBlockedBy(writerPid);
                var committed = modelService.updateModel(ownerId, group.getName(), update);
                assertEquals(group.getVersion() + 1, committed.getVersion());
                return snapshot;
              });
      var frozen = result.get(15, TimeUnit.SECONDS);
      assertEquals(m1.getId(), BuiltinExecution.parse(frozen.executionOverride()).modelId());
      assertEquals(m1.getId(), frozen.model().id());
      var committed =
          (ModelGroupDTO)
              modelService.listModels(ownerId).stream()
                  .filter(model -> model.getName().equals(group.getName()))
                  .findFirst()
                  .orElseThrow();
      assertEquals(group.getVersion() + 1, committed.getVersion());
      assertEquals(
          List.of(m2.getName(), m1.getName()),
          committed.getGroup().getMembers().stream()
              .map(ModelGroupMemberDTO::getModelName)
              .toList());
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS));
    }
  }

  /** 两个成员同时收窄输入类型时各自看不到对方的修改，必须由模型组行锁串行化，后提交者被拒绝。 */
  @Test
  void concurrentMemberUpdatesCannotLeaveAGroupWithoutACommonInputModality() throws Exception {
    // 两个成员属于不同 Provider，只有模型组行锁能让它们相互等待。
    providerService.createProvider(ownerId, provider("alpha-provider"));
    providerService.createProvider(ownerId, provider("omega-provider"));
    var modalities = List.of(ModelInputModality.TEXT, ModelInputModality.IMAGE);
    modelService.createModel(ownerId, model("alpha-provider", "alpha", modalities));
    modelService.createModel(ownerId, model("omega-provider", "omega", modalities));
    var request = new ModelGroupCreateDTO();
    request.setName("fallback");
    request.setGroup(group("alpha", "omega"));
    modelService.createModel(ownerId, request);

    var executor = Executors.newSingleThreadExecutor();
    try {
      var omegaUpdate =
          new TransactionTemplate(transactionManager)
              .execute(
                  status -> {
                    int alphaPid = backendPid();
                    modelService.updateModel(
                        ownerId,
                        "alpha",
                        update("alpha-provider", "alpha", ModelInputModality.TEXT));
                    var waiting =
                        executor.submit(
                            () ->
                                modelService.updateModel(
                                    ownerId,
                                    "omega",
                                    update("omega-provider", "omega", ModelInputModality.IMAGE)));
                    awaitBlockedBy(alphaPid);
                    return waiting;
                  });
      var rejected =
          assertInstanceOf(
              DomainException.class,
              assertThrows(ExecutionException.class, () -> omegaUpdate.get(15, TimeUnit.SECONDS))
                  .getCause());
      assertEquals(DomainErrorCode.IN_USE, rejected.code());
      assertEquals(List.of(ModelInputModality.TEXT), inputModalities("alpha"));
      assertEquals(modalities, inputModalities("omega"));
      assertEquals(List.of(ModelInputModality.TEXT), inputModalities("fallback"));
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS));
    }
  }

  /** 列表先读模型再读组成员；两次读取之间删除模型组，不能让整个列表失败。 */
  @Test
  void listReadsModelsAndGroupMembersFromOneSnapshot() throws Exception {
    var provider = providerService.createProvider(ownerId, provider("snapshot-provider"));
    modelService.createModel(ownerId, model(provider.getName(), "alpha"));
    modelService.createModel(ownerId, model(provider.getName(), "omega"));
    var request = new ModelGroupCreateDTO();
    request.setName("fallback");
    request.setGroup(group("alpha", "omega"));
    var group = modelService.createModel(ownerId, request);

    var executor = Executors.newSingleThreadExecutor();
    try {
      var listing =
          new TransactionTemplate(transactionManager)
              .execute(
                  status -> {
                    int writerPid = backendPid();
                    jdbc.execute("lock table model_group_member in access exclusive mode");
                    var reading = executor.submit(() -> modelService.listModels(ownerId));
                    awaitBlockedBy(writerPid);
                    modelService.deleteModel(ownerId, group.getName(), group.getVersion());
                    return reading;
                  });
      assertEquals(
          List.of("alpha", "fallback", "omega"),
          listing.get(15, TimeUnit.SECONDS).stream().map(ModelDTO::getName).toList());
      assertEquals(
          List.of("alpha", "omega"),
          modelService.listModels(ownerId).stream().map(ModelDTO::getName).toList());
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS));
    }
  }

  private List<ModelInputModality> inputModalities(String name) {
    return modelService.listModels(ownerId).stream()
        .filter(model -> model.getName().equals(name))
        .findFirst()
        .orElseThrow()
        .getConfig()
        .getAbilities()
        .getInputModalities();
  }

  private int backendPid() {
    return jdbc.queryForObject("select pg_backend_pid()", Integer.class);
  }

  private void awaitBlockedBy(int holderPid) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      if (Boolean.TRUE.equals(
          jdbc.queryForObject(
              "select exists(select 1 from pg_locks where not granted"
                  + " and ? = any(pg_blocking_pids(pid)))",
              Boolean.class,
              holderPid))) {
        return;
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("No session waited for the lock held by " + holderPid);
  }

  private static ModelGroupConfigDTO group(String first, String second) {
    var group = new ModelGroupConfigDTO();
    group.setFallbackStatusCodes(List.of(503));
    group.setCooldownSeconds(15);
    group.setMembers(List.of(member(first), member(second)));
    return group;
  }

  private static ModelGroupMemberDTO member(String name) {
    var member = new ModelGroupMemberDTO();
    member.setModelName(name);
    member.setVariant("default");
    return member;
  }

  private ProviderCreateDTO provider(String name) {
    ProviderCreateDTO create = new ProviderCreateDTO();
    create.setName(name);
    create.setProviderType(ProviderType.OPENAI);
    return create;
  }

  private ModelCreateDTO model(String providerName, String name) {
    SingleModelCreateDTO create = new SingleModelCreateDTO();
    create.setProviderName(providerName);
    create.setName(name);
    executable(create);
    return create;
  }

  private ModelCreateDTO model(
      String providerName, String name, List<ModelInputModality> modalities) {
    ModelCreateDTO create = model(providerName, name);
    ((SingleModelCreateDTO) create).getConfig().getAbilities().setInputModalities(modalities);
    return create;
  }

  /** 首次修改（版本 0）把模型的输入类型收窄为一种。 */
  private static ModelUpdateDTO update(
      String providerName, String name, ModelInputModality modality) {
    SingleModelUpdateDTO update = new SingleModelUpdateDTO();
    update.setProviderName(providerName);
    update.setName(name);
    executable(update);
    update.getConfig().getAbilities().setInputModalities(List.of(modality));
    update.setExpectedVersion(0L);
    return update;
  }

  private AgentCreateDTO agent(String model, String name) {
    AgentCreateDTO create = new AgentCreateDTO();
    create.setName(name);
    create.setDriver(BuiltinExecution.DRIVER);
    create.setDefaultModelId(modelRepository.getByName(ownerId, model).id());
    create.setVariant("default");
    create.setTools(List.of());
    create.setSkillIds(List.of());
    create.setSubagentIds(List.of());
    return create;
  }

  private AgentUpdateDTO update(AgentDTO current, List<String> subagentNames) {
    AgentUpdateDTO update = new AgentUpdateDTO();
    update.setDescription(current.getDescription());
    update.setDriver(current.getDriver());
    update.setSystemPrompt(current.getSystemPrompt());
    update.setDefaultModelId(current.getDefaultModelId());
    update.setVariant(current.getVariant());
    update.setTools(current.getTools());
    update.setSkillIds(current.getSkillIds());
    update.setSubagentIds(
        subagentNames.stream()
            .map(
                name ->
                    agentRepository
                        .getByReference(ownerId, new AgentNameReference(name, null))
                        .id())
            .toList());
    update.setExpectedVersion(current.getVersion());
    return update;
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(5, TimeUnit.SECONDS));
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while waiting for child transaction release", error);
    }
  }
}
