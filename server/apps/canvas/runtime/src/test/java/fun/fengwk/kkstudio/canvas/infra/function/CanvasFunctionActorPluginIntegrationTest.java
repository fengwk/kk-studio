package fun.fengwk.kkstudio.canvas.infra.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.canvas.CanvasFunctionRun;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRunStatus;
import fun.fengwk.kkstudio.canvas.CanvasFunctionUnknownResolution;
import fun.fengwk.kkstudio.canvas.CanvasFunctionVersion;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionDefinition;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionExecutionContext;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionOutputSpec;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionReferencePolicy;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmission;
import fun.fengwk.kkstudio.canvas.function.CanvasResourceKind;
import fun.fengwk.kkstudio.canvas.infra.platform.CanvasBlobResourceMaterializer;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionRunStateCodec;
import fun.fengwk.kkstudio.canvas.infra.postgresql.ClaimedRun;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptResources;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTasks;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.stream.Collectors;

/**
 * PostgreSQL integration for actor-scoped plugin instances throughout start, recovery, execution,
 * and cancellation.
 */
@Import(CanvasFunctionRuntimeTestSupport.FoundationConfiguration.class)
class CanvasFunctionActorPluginIntegrationTest extends CanvasFunctionRuntimeTestSupport {

  private static final String PLUGIN_ID = "actor-test";
  private static final String FUNCTION_NAME = "test.actor-plugin";
  private static final CanvasFunctionDefinition FUNCTION =
      new CanvasFunctionDefinition(
          FUNCTION_NAME,
          "Actor plugin",
          ARGS_SCHEMA,
          List.of(CanvasFunctionOutputSpec.named(CanvasResourceKind.TEXT, "result.txt")),
          new CanvasFunctionReferencePolicy(Set.of(CanvasResourceKind.IMAGE), 1, Map.of()));

  @Autowired private JdbcClient jdbcClient;
  @Autowired private CanvasFunctionRunStateCodec runStateCodec;

  @Test
  void pluginInstancesAndRecoveryUseThePersistedRunActor() {
    UUID firstUserId = UUID.randomUUID();
    UUID secondUserId = UUID.randomUUID();
    insertUser(firstUserId, "actor-plugin-first");
    insertUser(secondUserId, "actor-plugin-second");
    StudioPrincipal firstPrincipal = new StudioPrincipal(firstUserId, StudioRole.USER);
    StudioPrincipal secondPrincipal = new StudioPrincipal(secondUserId, StudioRole.USER);

    try (PluginRuntime plugins = new PluginRuntime()) {
      plugins.configurations.insertIfMissing(
          firstUserId, PLUGIN_ID, "{\"tenant\":\"first-config\"}");
      plugins.configurations.insertIfMissing(
          secondUserId, PLUGIN_ID, "{\"tenant\":\"second-config\"}");
      List<RecordingAdapter> configuredAdapters = plugins.adapters;
      PluginCanvasFunctionCatalogSource pluginSource = plugins.source;
      CanvasFunctionRunTransactions tx = plugins.tx;
      CanvasFunctionService service = plugins.service;
      CanvasFunctionWorker worker = plugins.worker;
      UUID canvasId = addDocument();
      UUID firstNodeId =
          addFunctionNode(canvasId, "first", FUNCTION_NAME, configWithoutReferences());
      UUID secondNodeId =
          addFunctionNode(canvasId, "second", FUNCTION_NAME, configWithoutReferences());
      CanvasFunctionVersion firstVersion = versionFor(pluginSource, firstUserId);
      CanvasFunctionVersion secondVersion = versionFor(pluginSource, secondUserId);
      CanvasFunctionRun firstStarted =
          transactions.execute(
              status ->
                  transactionsForStart(
                      tx, canvasId, firstNodeId, REQUEST_1, firstVersion, firstPrincipal));
      assertEquals(firstUserId, firstStarted.actorUserId());
      assertEquals(2, configuredAdapters.size());
      assertEquals(
          Set.of("{\"tenant\":\"first-config\"}", "{\"tenant\":\"second-config\"}"),
          configuredAdapters.stream()
              .map(adapter -> adapter.configJson)
              .collect(Collectors.toSet()));

      ClaimedRun firstClaim =
          workStore.claimNext(Duration.ofSeconds(30), UUID.randomUUID()).orElseThrow();
      assertEquals(firstNodeId, firstClaim.nodeId());
      var frozen = decode(firstClaim.run());
      transactions.execute(status -> tx.beginSubmit(frozen, firstClaim.leaseToken()));
      transactions.execute(
          status ->
              tx.checkpoint(
                  canvasId,
                  firstNodeId,
                  firstStarted.requestId(),
                  firstClaim.leaseToken(),
                  "SUBMITTED",
                  Map.of("externalId", "persisted-first-job")));
      assertTrue(
          Boolean.TRUE.equals(
              transactions.execute(
                  status ->
                      tx.markUnknown(
                          firstNodeId,
                          firstStarted.requestId(),
                          firstClaim.leaseToken(),
                          "external submission outcome requires verification"))));

      CanvasFunctionRun resumed =
          transactions.execute(
              status ->
                  tx.resolve(
                      canvasId,
                      firstNodeId,
                      REQUEST_1,
                      CanvasFunctionUnknownResolution.RESUME,
                      "verified persisted-first-job",
                      firstPrincipal));
      assertEquals(CanvasFunctionRunStatus.READY, resumed.status());
      ClaimedRun resumedClaim =
          workStore.claimNext(Duration.ofSeconds(30), UUID.randomUUID()).orElseThrow();
      assertEquals(firstNodeId, resumedClaim.nodeId());

      transactions.execute(
          status -> {
            worker.run(resumedClaim);
            return null;
          });

      CanvasFunctionRun completed = runRepository.findByNodeId(firstNodeId).orElseThrow();
      assertEquals(CanvasFunctionRunStatus.SUCCEEDED, completed.status());
      RecordingAdapter firstAdapter =
          adapterFor(configuredAdapters, "{\"tenant\":\"first-config\"}");
      assertEquals(
          0, firstAdapter.submits, "resuming SUBMITTED must not resubmit the external operation");
      assertEquals(1, firstAdapter.executions);
      assertEquals("persisted-first-job", firstAdapter.executedExternalId);

      CanvasFunctionRun secondStarted =
          transactions.execute(
              status ->
                  transactionsForStart(
                      tx, canvasId, secondNodeId, REQUEST_2, secondVersion, secondPrincipal));
      assertEquals(secondUserId, secondStarted.actorUserId());
      ClaimedRun secondClaim =
          workStore.claimNext(Duration.ofSeconds(30), UUID.randomUUID()).orElseThrow();
      assertEquals(secondNodeId, secondClaim.nodeId());
      transactions.execute(
          status -> {
            worker.run(secondClaim);
            return null;
          });
      CanvasFunctionRun secondCompleted = runRepository.findByNodeId(secondNodeId).orElseThrow();
      assertEquals(CanvasFunctionRunStatus.SUCCEEDED, secondCompleted.status());
      RecordingAdapter secondAdapter =
          adapterFor(configuredAdapters, "{\"tenant\":\"second-config\"}");
      assertEquals(1, secondAdapter.submits);
      assertEquals(1, secondAdapter.executions);

      UUID cancelNodeId =
          addFunctionNode(canvasId, "cancel", FUNCTION_NAME, configWithoutReferences());
      CanvasFunctionRun cancelStarted =
          transactions.execute(
              status ->
                  transactionsForStart(
                      tx,
                      canvasId,
                      cancelNodeId,
                      "00000000-0000-0000-0000-000000000103",
                      secondVersion,
                      secondPrincipal));
      assertThrows(
          DomainException.class,
          () ->
              transactions.execute(
                  status ->
                      service.cancel(
                          canvasId,
                          cancelNodeId,
                          cancelStarted.requestId().toString(),
                          firstPrincipal)));
      assertEquals(0, secondAdapter.cancellations);
      CanvasFunctionRun cancelled =
          transactions.execute(
              status ->
                  service.cancel(
                      canvasId,
                      cancelNodeId,
                      "00000000-0000-0000-0000-000000000103",
                      secondPrincipal));
      assertEquals(CanvasFunctionRunStatus.CANCELLED, cancelled.status());
      assertEquals(secondUserId, cancelStarted.actorUserId());
      assertEquals(secondUserId, cancelled.actorUserId());
      assertEquals(1, secondAdapter.cancellations);
    }
  }

  /** 外部任务属于提交时的插件配置：配置变化后转人工核查，新实例既不查询也不取消它。 */
  @Test
  void submittedRunsNeverReachAnInstanceWithChangedConfiguration() {
    UUID userId = UUID.randomUUID();
    insertUser(userId, "reconfigured-plugin");
    StudioPrincipal principal = new StudioPrincipal(userId, StudioRole.USER);
    String original = "{\"tenant\":\"original\"}";
    String changed = "{\"tenant\":\"changed\"}";

    try (PluginRuntime plugins = new PluginRuntime()) {
      plugins.configurations.insertIfMissing(userId, PLUGIN_ID, original);
      UUID canvasId = addDocument();
      UUID queriedNodeId =
          addFunctionNode(canvasId, "queried", FUNCTION_NAME, configWithoutReferences());
      ClaimedRun submitted =
          startSubmittedRun(plugins, canvasId, queriedNodeId, REQUEST_1, principal);
      UUID cancelledNodeId =
          addFunctionNode(canvasId, "cancelled", FUNCTION_NAME, configWithoutReferences());
      startSubmittedRun(plugins, canvasId, cancelledNodeId, REQUEST_2, principal);

      assertTrue(plugins.configurations.update(userId, PLUGIN_ID, 1L, changed));
      CanvasFunctionRun cancelled =
          transactions.execute(
              status -> plugins.service.cancel(canvasId, cancelledNodeId, REQUEST_2, principal));
      assertTrue(workStore.reschedule(submitted, Duration.ZERO));
      ClaimedRun queried =
          workStore.claimNext(Duration.ofSeconds(30), UUID.randomUUID()).orElseThrow();
      assertEquals(queriedNodeId, queried.nodeId());
      transactions.execute(
          status -> {
            plugins.worker.run(queried);
            return null;
          });

      CanvasFunctionRun unresolved = runRepository.findByNodeId(queriedNodeId).orElseThrow();
      assertEquals(CanvasFunctionRunStatus.UNKNOWN, unresolved.status());
      assertEquals(
          "Original Canvas Function plugin configuration is unavailable;"
              + " verify the external result manually",
          unresolved.error());
      assertEquals(Map.of("externalId", REQUEST_1), decode(unresolved).adapterState());
      assertEquals(CanvasFunctionRunStatus.CANCELLED, cancelled.status());
      assertEquals(
          Set.of(original, changed),
          plugins.adapters.stream().map(adapter -> adapter.configJson).collect(Collectors.toSet()));
      for (RecordingAdapter adapter : plugins.adapters) {
        assertEquals(0, adapter.executions, adapter.configJson);
        assertEquals(0, adapter.cancellations, adapter.configJson);
      }
    }
  }

  /** 用当前插件配置认领并提交外部任务，返回仍持有的认领。 */
  private ClaimedRun startSubmittedRun(
      PluginRuntime plugins,
      UUID canvasId,
      UUID nodeId,
      String requestId,
      StudioPrincipal principal) {
    CanvasFunctionVersion version = versionFor(plugins.source, principal.userId());
    transactions.execute(
        status ->
            transactionsForStart(plugins.tx, canvasId, nodeId, requestId, version, principal));
    ClaimedRun claim = workStore.claimNext(Duration.ofSeconds(30), UUID.randomUUID()).orElseThrow();
    assertEquals(nodeId, claim.nodeId());
    transactions.execute(
        status ->
            plugins.tx.confirmSubmitted(
                plugins.tx.beginSubmit(decode(claim.run()), claim.leaseToken()),
                Map.of("externalId", requestId),
                claim.leaseToken()));
    return claim;
  }

  private CanvasFunctionRun transactionsForStart(
      CanvasFunctionRunTransactions tx,
      UUID canvasId,
      UUID nodeId,
      String requestId,
      CanvasFunctionVersion version,
      StudioPrincipal principal) {
    return tx.start(canvasId, nodeId, requestId, version, principal).run();
  }

  private CanvasFunctionVersion versionFor(PluginCanvasFunctionCatalogSource source, UUID actorId) {
    try (PluginCanvasFunctionCatalogSource.Lease lease = source.acquire(actorId)) {
      return new CanvasFunctionVersion(
          CanvasFunctionCatalog.definitionFingerprint(
              lease.catalog().find(FUNCTION_NAME).orElseThrow().function()));
    }
  }

  private void insertUser(UUID userId, String username) {
    jdbc.update(
        "insert into studio_user (id, username, password_hash, role) values (?, ?, ?, ?)",
        userId,
        username,
        "test-only",
        "USER");
  }

  /** 真实插件目录、配置仓库与 Canvas Function Runtime 的组合，适配器由 {@link TestPlugin} 记录。 */
  private final class PluginRuntime implements AutoCloseable {

    private final PluginConfigurationRepository configurations =
        new PluginConfigurationRepository(jdbcClient);
    private final List<RecordingAdapter> adapters = new CopyOnWriteArrayList<>();
    private final PluginCatalogRuntime catalog =
        new PluginCatalogRuntime(
            new PluginRegistry(List.of(new TestPlugin(adapters))),
            configurations,
            (owner, definition, config) -> testPluginContext(),
            snapshot -> PluginCanvasFunctionCatalog.from(snapshot, List.of()),
            8,
            Duration.ofMinutes(5),
            Clock.systemUTC());
    private final PluginCanvasFunctionCatalogSource source =
        new PluginCanvasFunctionCatalogSource(catalog);
    private final CanvasFunctionRunTransactions tx = transactionsFor(source);
    private final CanvasFunctionService service =
        new CanvasFunctionService(canvasStore, runRepository, tx, source, runStateCodec);
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final CanvasFunctionWorker worker =
        new CanvasFunctionWorker(
            runRepository,
            source,
            runStateCodec,
            tx,
            blobAccess.access(),
            materializers(),
            workStore,
            new CanvasFunctionRuntimeProperties(),
            scheduler);

    private ObjectProvider<CanvasBlobResourceMaterializer> materializers() {
      @SuppressWarnings("unchecked")
      ObjectProvider<CanvasBlobResourceMaterializer> materializers = mock(ObjectProvider.class);
      when(materializers.getIfAvailable())
          .thenReturn(
              new CanvasBlobResourceMaterializer(
                  mock(StorageUploadService.class),
                  mock(StorageBlobManager.class),
                  canvasStore,
                  runRepository,
                  pinRepository,
                  resourceRepository,
                  transactions));
      return materializers;
    }

    @Override
    public void close() {
      scheduler.shutdownNow();
      catalog.close();
    }
  }

  private static PluginContext testPluginContext() {
    return new PluginContext(
        new PluginCredentialAccess() {
          @Override
          public PluginCredentialSnapshot resolve() {
            throw new UnsupportedOperationException("credentials are not used in this test");
          }

          @Override
          public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
            return false;
          }
        },
        mock(PluginResourceGateway.class),
        mock(PluginPromptTasks.class),
        mock(PluginPromptResources.class));
  }

  private static RecordingAdapter adapterFor(List<RecordingAdapter> adapters, String configJson) {
    return adapters.stream()
        .filter(adapter -> adapter.configJson.equals(configJson))
        .findFirst()
        .orElseThrow();
  }

  private static final class TestPlugin implements Plugin {

    private final PluginDescriptor descriptor =
        new PluginDescriptor(PLUGIN_ID, "Actor test", "1.0");
    private final PluginConfigSchema schema =
        new PluginConfigSchema(
            new InputSchema(
                null, Map.of("tenant", new StringSchema(null)), Set.of("tenant"), false),
            "{\"tenant\":\"default\"}",
            Map.of());
    private final List<RecordingAdapter> adapters;

    private TestPlugin(List<RecordingAdapter> adapters) {
      this.adapters = adapters;
    }

    @Override
    public PluginDescriptor descriptor() {
      return descriptor;
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return schema;
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.None();
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      RecordingAdapter adapter = new RecordingAdapter(config.valuesJson());
      adapters.add(adapter);
      return new PluginInstance() {
        @Override
        public <T> List<T> contributions(Class<T> type) {
          return PluginInstance.contributionsOf(type, List.of(adapter));
        }

        @Override
        public void close() {}
      };
    }
  }

  private static final class RecordingAdapter implements CanvasFunctionAdapter {

    private final String configJson;
    private int submits;
    private int executions;
    private int cancellations;
    private String executedExternalId;

    private RecordingAdapter(String configJson) {
      this.configJson = configJson;
    }

    @Override
    public List<CanvasFunctionDefinition> functions() {
      return List.of(FUNCTION);
    }

    @Override
    public boolean enabled() {
      return true;
    }

    @Override
    public String unavailableReason() {
      return null;
    }

    @Override
    public void preflight(CanvasFunctionFrozenRun run) {}

    @Override
    public Optional<CanvasFunctionSubmission> prepare(
        CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
      return Optional.of(
          () -> {
            submits++;
            return run.adapterState();
          });
    }

    @Override
    public List<UUID> execute(CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
      executions++;
      executedExternalId = (String) run.adapterState().get("externalId");
      return List.of(context.materializeTextOutput(run.output(0), "executed by " + configJson));
    }

    @Override
    public void cancel(CanvasFunctionFrozenRun run) {
      cancellations++;
    }
  }
}
