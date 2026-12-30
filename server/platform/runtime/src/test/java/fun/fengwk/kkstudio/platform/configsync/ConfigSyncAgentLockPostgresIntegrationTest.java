package fun.fengwk.kkstudio.platform.configsync;

import static fun.fengwk.kkstudio.platform.catalog.model.ModelTestData.executable;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.catalog.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentNameReference;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentEditablePropertiesDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncParser.BuiltinModelSpec;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Proves Config Sync locks existing Agent edge targets before its first Model lock. */
class ConfigSyncAgentLockPostgresIntegrationTest extends PostgresSpringTestSupport {
  private static final String PROVIDER = "sync-lock-provider";
  private static final String MODEL = "sync-lock-model";
  private static final String SUBAGENT = "sync-lock-subagent";

  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private ProviderService providerService;
  @Autowired private ModelService modelService;
  @Autowired private ModelRepository modelRepository;
  @Autowired private AgentRepository agentRepository;
  @Autowired private AgentService agentService;
  @Autowired private ConfigSyncApplier applier;
  @MockitoBean private SpaceAccess spaceAccess;
  @MockitoBean private HarnessTurnAuthorization harnessTurnAuthorization;

  private Long owner;
  private Long modelId;

  @BeforeEach
  void createCatalog() {
    owner = TestIds.next();
    jdbc.update(
        "insert into studio_user (id, username, password_hash, role) values (?, ?, 'test', 'USER')",
        owner,
        "configsync-lock-" + owner.toString().substring(0, 8));

    ProviderCreateDTO provider = new ProviderCreateDTO();
    provider.setName(PROVIDER);
    provider.setProviderType(ProviderType.OPENAI);
    provider.setBaseUrl("https://api.example.com/v1");
    ProviderDTO createdProvider = providerService.createProvider(owner, provider);

    SingleModelCreateDTO model = new SingleModelCreateDTO();
    model.setName(MODEL);
    model.setProviderName(createdProvider.getName());
    model.setModelId("sync-lock-wire-model");
    executable(model);
    ModelDTO createdModel = modelService.createModel(owner, model);
    modelId = modelRepository.getByName(owner, createdModel.getName()).id();
    agentService.createAgent(owner, builtinAgent(SUBAGENT, modelId));
  }

  @Test
  void importerWaitsForExistingSubagentBeforeLockingItsSelectedModel() throws Exception {
    Agent subagent = agentRepository.getByReference(owner, new AgentNameReference(SUBAGENT, null));
    CountDownLatch writerLockedAgent = new CountDownLatch(1);
    CountDownLatch importerPidReady = new CountDownLatch(1);
    CountDownLatch allowWriterUpdate = new CountDownLatch(1);
    AtomicInteger writerPid = new AtomicInteger();
    AtomicInteger importerPid = new AtomicInteger();
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> writer =
          executor.submit(
              () ->
                  new TransactionTemplate(transactionManager)
                      .executeWithoutResult(
                          status -> {
                            writerPid.set(pid());
                            assertNotNull(agentRepository.getByIdForUpdate(owner, subagent.id()));
                            writerLockedAgent.countDown();
                            await(allowWriterUpdate);
                            agentService.updateAgent(
                                owner,
                                agentService.listAgents(owner).stream()
                                    .filter(a -> a.getName().equals(SUBAGENT))
                                    .findFirst()
                                    .orElseThrow()
                                    .getId(),
                                updateSubagent(subagent, modelId));
                          }));
      assertTrue(writerLockedAgent.await(10, TimeUnit.SECONDS));

      Future<?> importer =
          executor.submit(
              () ->
                  new TransactionTemplate(transactionManager)
                      .executeWithoutResult(
                          status -> {
                            importerPid.set(pid());
                            importerPidReady.countDown();
                            applier.apply(owner, importPlan());
                          }));
      assertTrue(importerPidReady.await(10, TimeUnit.SECONDS));
      awaitBlockedBy(importerPid.get(), writerPid.get());

      allowWriterUpdate.countDown();
      writer.get(20, TimeUnit.SECONDS);
      importer.get(20, TimeUnit.SECONDS);
    } finally {
      allowWriterUpdate.countDown();
      executor.shutdownNow();
    }

    Agent imported =
        agentRepository.getByReference(
            owner, new AgentNameReference("sync-lock-imported-root", null));
    assertNotNull(imported);
    assertEquals(List.of(subagent.id()), imported.subagentIds());
  }

  private ConfigSyncPlan importPlan() {
    AgentEditablePropertiesDTO properties = new AgentEditablePropertiesDTO();
    properties.setDriver(BuiltinExecution.DRIVER);
    properties.setSystemPrompt("portable");
    properties.setVariant("default");
    properties.setTools(List.of());
    properties.setSkillIds(List.of());
    return new ConfigSyncPlan(
        List.of(),
        List.of(),
        List.of(),
        List.of(
            new ConfigSyncParser.AgentSpec(
                "sync-lock-imported-root",
                new BuiltinModelSpec(MODEL, "default"),
                properties,
                List.of(SUBAGENT),
                List.of(),
                null)),
        List.of(),
        List.of(),
        List.of());
  }

  private static AgentCreateDTO builtinAgent(String name, Long selectedModelId) {
    AgentCreateDTO create = new AgentCreateDTO();
    create.setName(name);
    create.setDriver(BuiltinExecution.DRIVER);
    create.setDefaultModelId(selectedModelId);
    create.setVariant("default");
    create.setTools(List.of());
    create.setSkillIds(List.of());
    create.setSubagentIds(List.of());
    return create;
  }

  private static AgentUpdateDTO updateSubagent(Agent current, Long selectedModelId) {
    AgentUpdateDTO update = new AgentUpdateDTO();
    update.setExpectedVersion(current.version());
    update.setDriver(BuiltinExecution.DRIVER);
    update.setDefaultModelId(selectedModelId);
    update.setVariant("default");
    update.setTools(List.of());
    update.setSkillIds(List.of());
    update.setSystemPrompt(((AgentConfig.Builtin) current.config()).systemPrompt());
    update.setDescription("updated while import waits");
    update.setSubagentIds(List.of());
    return update;
  }

  private int pid() {
    return jdbc.queryForObject("select pg_backend_pid()", Integer.class);
  }

  private void awaitBlockedBy(int blockedPid, int blockerPid) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    while (System.nanoTime() < deadline) {
      List<Integer> blockers =
          jdbc.queryForList("select unnest(pg_blocking_pids(?))", Integer.class, blockedPid);
      if (blockers.contains(blockerPid)) {
        return;
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("Config Sync must wait on the existing Agent row before Model work");
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(15, TimeUnit.SECONDS));
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while coordinating PostgreSQL transactions", error);
    }
  }
}
