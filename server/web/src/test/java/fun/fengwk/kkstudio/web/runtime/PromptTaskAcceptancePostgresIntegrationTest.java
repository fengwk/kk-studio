package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.canvas.CanvasFunction;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRun;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRunStatus;
import fun.fengwk.kkstudio.canvas.CanvasFunctionVersion;
import fun.fengwk.kkstudio.canvas.CanvasTransform;
import fun.fengwk.kkstudio.canvas.NodeRecord;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.function.CanvasJson;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionRunTransactions;
import fun.fengwk.kkstudio.canvas.infra.function.fake.FakeCanvasFunctionAdapter;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasStore;
import fun.fengwk.kkstudio.chatspace.ChatSpaceCanvases;
import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinReceipt;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.SystemReminder;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.builtin.store.testing.SingleModelGateway;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.agenttask.AgentTaskService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcherConfig;
import fun.fengwk.kkstudio.platform.harness.prompt.PluginPromptTaskService;
import fun.fengwk.kkstudio.platform.harness.task.AgentBranchSettingsMaterializer;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptContent;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptResources;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.storage.InMemoryS3StorageService;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.storage.WebStorageS3TestConfiguration;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Prompt 窄端口在 web 组合根的真实 PostgreSQL 接受事务回归。
 *
 * <p>测试意图：只有真实事务、真实会话引用管理、真实存储上传行才能证明的三件事——插件提交的媒体必须在接受事务内物化为 durable RESOURCE
 * 且释放上传归属、任一步失败必须整体回滚（不留 Session/Thread/Command/Join/引用，也不消费别人的暂存物）、同一命令的精确回放绝不重复消费。
 *
 * <p>测试上下文按 {@link WebPostgresTestSupport} 关闭生产 work dispatcher，因此这里只证明接受事务事实，不依赖任何模型执行；存储后台维护
 * 在提交后清理对象与上传行；上传归属由接受事务当场释放。媒体类型由存储边界探测真实 PNG 字节。
 */
@Import({
  WebStorageS3TestConfiguration.class,
  PromptTaskAcceptancePostgresIntegrationTest.PromptTaskTestPluginConfiguration.class
})
@TestPropertySource(
    properties = {
      "kk-studio.storage.s3.endpoint=http://minio.example.local:9000",
      "kk-studio.storage.s3.public-endpoint=https://cdn.example.com",
      "kk-studio.storage.s3.region=us-east-1",
      "kk-studio.storage.s3.bucket=test-bucket",
      "kk-studio.storage.s3.access-key=local-test-access-key",
      "kk-studio.storage.s3.secret-key=local-test-secret-key"
    })
class PromptTaskAcceptancePostgresIntegrationTest extends WebPostgresTestSupport {

  private static final Duration REVOCATION_TIMEOUT = Duration.ofSeconds(8);
  private static final String AGENT = "default-assistant";
  private static final String CANVAS_FUNCTION = "fake-image";
  private static final String PROMPT_TEST_PLUGIN_ID = "prompt-task-test";
  private static final String PROMPT_AGENT_CONFIG = "promptAgentId";
  private static final String SYSTEM_TEXT = "plugin trusted prelude";
  private static final String PROMPT_TEXT = "render this reference";
  private static final String MEDIA_NAME = "tiny.png";
  private static final String MEDIA_TYPE = "image/png";

  @Autowired private PluginPromptTaskService promptTasks;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private StudioAccountService accounts;
  @Autowired private PostCommitDispatcher postCommitDispatcher;
  @Autowired private AgentService agents;
  @Autowired private EnvironmentService environments;
  @Autowired private ChatSpaceCanvases chatSpaceCanvases;
  @Autowired private PostgresqlCanvasStore canvasStore;
  @Autowired private PluginCanvasFunctionCatalogSource canvasCatalog;
  @Autowired private CanvasFunctionRunTransactions canvasRuns;
  @Autowired private PluginPromptResources promptResources;
  @Autowired private PluginConfigurationRepository pluginConfigurations;
  @Autowired private HarnessRuntime runtime;
  @Autowired private HarnessStore harnessStore;
  @Autowired private ThreadProcessor threadProcessor;
  @Autowired private AgentBranchSettingsMaterializer settingsMaterializer;
  @Autowired private InMemoryS3StorageService s3Storage;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private ModelProcessor modelProcessor;
  @Autowired private ToolProcessor toolProcessor;
  @MockitoSpyBean private AgentTaskService agentTaskService;

  private UUID actorUserId;
  private UUID spaceOwnerId;
  private UUID spaceId;
  private UUID configuredAgentId;
  private UUID undeclaredAgentId;
  private UUID canvasId;
  private UUID nodeId;
  private UUID requestId;
  private CanvasFunctionVersion canvasFunctionVersion;
  private PluginPromptTaskOrigin origin;

  @BeforeEach
  void createAcceptedCanvasOperation() {
    s3Storage.clear();
    actorUserId = agentOwnerUserId();
    configuredAgentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = ?",
            UUID.class,
            actorUserId,
            AGENT);
    String pluginValues = "{\"promptAgentId\":\"" + configuredAgentId + "\"}";
    pluginConfigurations.insertIfMissing(actorUserId, PROMPT_TEST_PLUGIN_ID, pluginValues);
    undeclaredAgentId = UUID.randomUUID();
    jdbc.update(
        "insert into agent (id, owner_user_id, name, description, driver, default_model_id,"
            + " system_prompt, variant, tools, use_project_skills, runtime, runtime_model, effort,"
            + " native_agent, launch_args) select ?, owner_user_id, 'prompt-other-agent',"
            + " description, driver, default_model_id, system_prompt, variant, tools,"
            + " use_project_skills, runtime, runtime_model, effort, native_agent, launch_args"
            + " from agent where id = ?",
        undeclaredAgentId,
        configuredAgentId);

    spaceOwnerId = accounts.create("prompt-space-owner", "test-password-123", StudioRole.USER).id();
    spaceId = chatSpaces.create(spaceOwnerId, "Prompt task origin").id();
    chatSpaces.putMember(spaceOwnerId, spaceId, actorUserId, Role.MEMBER);
    canvasId =
        chatSpaceCanvases
            .create(
                actorUserId,
                spaceId,
                UUID.randomUUID(),
                new ChatSpaceCanvases.CreateRequest(
                    null,
                    "Prompt task origin",
                    chatSpaces.requireMember(actorUserId, spaceId).treeVersion()))
            .canvasId();
    nodeId = UUID.randomUUID();
    requestId = UUID.randomUUID();
    canvasStore.addNode(
        new NodeRecord(
            nodeId,
            canvasId,
            "Image",
            new CanvasTransform(0, 0, 100, 100),
            null,
            new CanvasFunction(CANVAS_FUNCTION, CanvasJson.parseObject("{\"prompt\":\"test\"}"))));

    try (PluginCanvasFunctionCatalogSource.Lease lease = canvasCatalog.acquire(actorUserId)) {
      var definition = lease.catalog().find(CANVAS_FUNCTION).orElseThrow().function();
      canvasFunctionVersion =
          new CanvasFunctionVersion(CanvasFunctionCatalog.definitionFingerprint(definition));
    }
    StudioPrincipal actor = new StudioPrincipal(actorUserId, StudioRole.ADMIN);
    CanvasFunctionRun accepted =
        canvasRuns
            .start(canvasId, nodeId, requestId.toString(), canvasFunctionVersion, actor)
            .run();
    assertEquals(CanvasFunctionRunStatus.READY, accepted.status());
    assertEquals(actorUserId, accepted.actorUserId());
    assertEquals(1, count("canvas_function_run", "node_id", nodeId));
    assertEquals(
        requestId,
        jdbc.queryForObject(
            "select request_id from canvas_function_run where node_id = ?", UUID.class, nodeId));
    assertEquals(
        actorUserId,
        jdbc.queryForObject(
            "select actor_user_id from canvas_function_run where node_id = ?", UUID.class, nodeId));
    origin = new PluginPromptTaskOrigin(nodeId, requestId);
  }

  @Test
  void submitMaterializesStagedMediaIntoDurableSessionResource() throws IOException {
    PluginPromptResources.StagedResource staged = stageMedia();
    assertEquals(1, count("storage_upload", "id", staged.uploadId()));
    assertEquals(
        1L, blobRefCount(staged.blobId()), "staging must bind the blob to the upload owner");

    UUID taskId =
        promptTasks.submit(
            origin,
            configuredAgentId,
            SYSTEM_TEXT,
            List.of(
                new PluginPromptContent.Text(PROMPT_TEXT), new PluginPromptContent.Media(staged)));

    UUID sessionId = readSessionId(taskId);
    assertEquals(1, count("harness_thread", "id", taskId));
    assertEquals(1, count("harness_session", "id", sessionId));
    // 接受事务内物化：Session 恰好取得一条 durable 引用，且上传归属已被请求释放（上传行本身由后台维护收敛）。
    assertEquals(1, count("session_blob_ref", "session_id", sessionId));
    assertEquals(
        staged.blobId(),
        jdbc.queryForObject(
            "select blob_id from session_blob_ref where session_id = ?", UUID.class, sessionId));
    assertEquals(0, unreleasedUploads(staged.uploadId()));
    assertEquals(1L, blobRefCount(staged.blobId()));
    assertEquals(
        1,
        count(
            "harness_thread_join", "invocation_id", PluginPromptTaskService.invocationId(taskId)));
    assertEquals(
        JoinDelivery.RECEIPT_ONLY.name(),
        jdbc.queryForObject(
            "select delivery from harness_thread_join where invocation_id = ?",
            String.class,
            PluginPromptTaskService.invocationId(taskId)));

    // durable 命令的 model-visible 形态与插件给定的顺序一致：前导 system reminder、插件文本、权威文件名 RESOURCE。
    assertEquals(
        settingsMaterializer.materialize(actorUserId, configuredAgentId, AGENT),
        rootSettings(sessionId),
        "the task must accept the source prompt with the agent catalog settings");
    List<AgentMessageContent> contents = durablePromptContents(taskId);
    assertEquals(3, contents.size());
    assertEquals(
        new TextMessageContent(SystemReminder.wrap(SYSTEM_TEXT) + "\n\n"), contents.get(0));
    assertEquals(new TextMessageContent(PROMPT_TEXT), contents.get(1));
    ResourceMessageContent media = assertInstanceOf(ResourceMessageContent.class, contents.get(2));
    assertEquals(staged.blobId(), media.blobId());
    assertEquals(MEDIA_NAME, media.name());
    assertNull(media.totalBytes(), "staged media must not be recorded as externalized text");
  }

  @Test
  void rejectsDifferentValidAgentUuidNotDeclaredByBoundPluginConfiguration() {
    assertThrows(
        IllegalStateException.class,
        () ->
            promptTasks.submit(
                origin,
                undeclaredAgentId,
                SYSTEM_TEXT,
                List.of(new PluginPromptContent.Text(PROMPT_TEXT))));

    assertEquals(0, count("harness_thread", "id", PluginPromptTaskService.taskId(origin)));
  }

  @Test
  void rejectsWhenBoundPluginConfigurationRevisionHasDrifted() {
    assertEquals(
        1,
        jdbc.update(
            "update plugin_configuration set version = version + 1 where owner_user_id = ?"
                + " and plugin_id = ?",
            actorUserId,
            PROMPT_TEST_PLUGIN_ID));

    assertThrows(
        IllegalStateException.class,
        () ->
            promptTasks.submit(
                origin,
                configuredAgentId,
                SYSTEM_TEXT,
                List.of(new PluginPromptContent.Text(PROMPT_TEXT))));

    assertEquals(0, count("harness_thread", "id", PluginPromptTaskService.taskId(origin)));
  }

  @Test
  void rejectsWhenBoundPluginConfigurationFingerprintHasDrifted() {
    String changedValues = "{\"promptAgentId\":\"" + undeclaredAgentId + "\"}";
    assertEquals(
        1,
        jdbc.update(
            "update plugin_configuration set config = cast(? as jsonb)"
                + " where owner_user_id = ? and plugin_id = ?",
            changedValues,
            actorUserId,
            PROMPT_TEST_PLUGIN_ID));

    assertThrows(
        IllegalStateException.class,
        () ->
            promptTasks.submit(
                origin,
                configuredAgentId,
                SYSTEM_TEXT,
                List.of(new PluginPromptContent.Text(PROMPT_TEXT))));

    assertEquals(0, count("harness_thread", "id", PluginPromptTaskService.taskId(origin)));
  }

  // Only the committed disable stops the accepted Prompt and its dependent Canvas Run.
  @Test
  void revocationStopsTheAcceptedTaskAfterCommitWithoutCrossModuleWriteLock()
      throws InterruptedException {
    UUID taskId =
        promptTasks.submit(
            origin,
            configuredAgentId,
            SYSTEM_TEXT,
            List.of(new PluginPromptContent.Text(PROMPT_TEXT)));
    accounts.create("prompt-revocation-backup-admin", "test-password-123", StudioRole.ADMIN);
    var transaction = new TransactionTemplate(transactionManager);
    assertEquals(
        ThreadExecutionControl.RUNNABLE,
        runtime.getThreadSnapshot(taskId).thread().executionControl());
    assertEquals(1, threadWorkCount(taskId));

    transaction.executeWithoutResult(
        status -> {
          accounts.update(actorUserId, null, null, null, false);
          // Account disable stays on the shortest path; downstream revocation waits for commit.
          assertEquals(
              ThreadExecutionControl.RUNNABLE,
              runtime.getThreadSnapshot(taskId).thread().executionControl());
          assertEquals(1, threadWorkCount(taskId));
          status.setRollbackOnly();
        });
    assertEquals(
        ThreadExecutionControl.RUNNABLE,
        runtime.getThreadSnapshot(taskId).thread().executionControl());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from studio_user where id = ? and disabled_at is null",
            Integer.class,
            actorUserId));
    assertEquals(1, threadWorkCount(taskId));

    accounts.update(actorUserId, null, null, null, false);
    awaitRevocation(taskId, nodeId);
    assertEquals(
        ThreadExecutionControl.STOPPED,
        runtime.getThreadSnapshot(taskId).thread().executionControl());
    assertEquals(0, threadWorkCount(taskId));
    assertEquals(CanvasFunctionRunStatus.FAILED, canvasRunStatus(nodeId));
    assertEquals(0, canvasRunWorkCount(nodeId));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from studio_user where id = ? and disabled_at is not null",
            Integer.class,
            actorUserId));
    promptTasks.stop(origin);
    assertEquals(
        1,
        count(
            "harness_thread_join", "invocation_id", PluginPromptTaskService.invocationId(taskId)));
  }

  // Observe the Thread-row wait before bumping version to verify stop uses the locked version.
  @Test
  void stopUsesThreadVersionAfterConcurrentVersionBump() throws Exception {
    UUID taskId =
        promptTasks.submit(
            origin,
            configuredAgentId,
            SYSTEM_TEXT,
            List.of(new PluginPromptContent.Text(PROMPT_TEXT)));
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<?> stopping =
          new TransactionTemplate(transactionManager)
              .execute(
                  status -> {
                    int blockerPid = jdbc.queryForObject("select pg_backend_pid()", Integer.class);
                    jdbc.queryForObject(
                        "select id from harness_thread where id = ? for update",
                        UUID.class,
                        taskId);
                    Future<?> pending = executor.submit(() -> promptTasks.stop(origin));
                    awaitThreadRowLock(blockerPid);
                    assertEquals(
                        1,
                        jdbc.update(
                            "update harness_thread set version = version + 1 where id = ?",
                            taskId));
                    return pending;
                  });
      stopping.get(10, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
    }

    assertEquals(
        ThreadExecutionControl.STOPPED,
        runtime.getThreadSnapshot(taskId).thread().executionControl());
    assertEquals(0, threadWorkCount(taskId));
    assertEquals(
        1,
        count(
            "harness_thread_join", "invocation_id", PluginPromptTaskService.invocationId(taskId)));
  }

  // Both accepted work items depend on the actor's membership in the frozen Canvas space.
  @Test
  void removingCanvasMemberStopsItsAcceptedPromptAndRun() throws InterruptedException {
    UUID taskId =
        promptTasks.submit(
            origin,
            configuredAgentId,
            SYSTEM_TEXT,
            List.of(new PluginPromptContent.Text(PROMPT_TEXT)));

    // Both production admission paths must freeze the same real space, never the Canvas ID.
    assertNotEquals(canvasId, spaceId);
    assertEquals(
        spaceId,
        jdbc.queryForObject(
            "select space_id from canvas_function_run where node_id = ?", UUID.class, nodeId));
    assertEquals(
        spaceId,
        jdbc.queryForObject(
            """
            select (payload #>> '{identity,spaceId}')::uuid
            from harness_thread_command where thread_id = ? and kind = 'USER_MESSAGE'
            """,
            UUID.class,
            taskId));

    chatSpaces.removeMember(spaceOwnerId, spaceId, actorUserId);
    awaitRevocation(taskId, nodeId);

    assertEquals(
        ThreadExecutionControl.STOPPED,
        runtime.getThreadSnapshot(taskId).thread().executionControl());
    assertEquals(0, threadWorkCount(taskId));
    assertEquals(CanvasFunctionRunStatus.FAILED, canvasRunStatus(nodeId));
    assertEquals(0, canvasRunWorkCount(nodeId));
  }

  // Prompts use an owned Agent, not an Environment; common ownership alone is not an asset
  // dependency.
  @Test
  void deletingEnvironmentLeavesPromptAndCanvasRunActive() throws Exception {
    var request = new EnvironmentCreateDTO();
    request.setName("Unrelated to plugin prompts");
    request.setDaemonConfig(new DaemonConfigDTO());
    var environment = environments.create(actorUserId, request);
    UUID taskId =
        promptTasks.submit(
            origin,
            configuredAgentId,
            SYSTEM_TEXT,
            List.of(new PluginPromptContent.Text(PROMPT_TEXT)));

    environments.delete(
        actorUserId,
        EnvironmentId.of(UUID.fromString(environment.getId())),
        environment.getVersion());
    awaitPostCommitBarrier();

    assertEquals(
        ThreadExecutionControl.RUNNABLE,
        runtime.getThreadSnapshot(taskId).thread().executionControl());
    assertEquals(1, threadWorkCount(taskId));
    assertEquals(CanvasFunctionRunStatus.READY, canvasRunStatus(nodeId));
    assertEquals(1, canvasRunWorkCount(nodeId));
  }

  // A live Canvas/Thread acceptance survives rejected DELETE, then is revoked by real archive.
  @Test
  void archivingConfiguredPromptAgentStopsItsQueuedTaskAndExactCanvasRunAfterCommit()
      throws InterruptedException {
    UUID taskId =
        promptTasks.submit(
            origin,
            configuredAgentId,
            SYSTEM_TEXT,
            List.of(new PluginPromptContent.Text(PROMPT_TEXT)));

    UUID unrelatedNodeId = UUID.randomUUID();
    UUID unrelatedRequestId = UUID.randomUUID();
    canvasStore.addNode(
        new NodeRecord(
            unrelatedNodeId,
            canvasId,
            "Unrelated image",
            new CanvasTransform(200, 0, 100, 100),
            null,
            new CanvasFunction(CANVAS_FUNCTION, CanvasJson.parseObject("{\"prompt\":\"other\"}"))));
    CanvasFunctionRun unrelatedRun =
        canvasRuns
            .start(
                canvasId,
                unrelatedNodeId,
                unrelatedRequestId.toString(),
                canvasFunctionVersion,
                new StudioPrincipal(actorUserId, StudioRole.ADMIN))
            .run();
    assertEquals(CanvasFunctionRunStatus.READY, unrelatedRun.status());
    assertEquals(
        ThreadExecutionControl.RUNNABLE,
        runtime.getThreadSnapshot(taskId).thread().executionControl());
    assertEquals(CanvasFunctionRunStatus.READY, canvasRunStatus(nodeId));
    assertEquals(CanvasFunctionRunStatus.READY, canvasRunStatus(unrelatedNodeId));

    long agentVersion =
        jdbc.queryForObject(
            "select version from agent where id = ?", Long.class, configuredAgentId);

    var transaction = new TransactionTemplate(transactionManager);
    transaction.executeWithoutResult(
        status -> {
          agents.deleteAgent(
              actorUserId,
              agents.listAgents(actorUserId).stream()
                  .filter(a -> a.getName().equals(AGENT))
                  .findFirst()
                  .orElseThrow()
                  .getId(),
              agentVersion);
          // Agent archive writes only the agent row; downstream listeners run after commit.
          assertEquals(
              ThreadExecutionControl.RUNNABLE,
              runtime.getThreadSnapshot(taskId).thread().executionControl());
          assertEquals(1, threadWorkCount(taskId));
          assertEquals(CanvasFunctionRunStatus.READY, canvasRunStatus(nodeId));
          assertEquals(1, canvasRunWorkCount(nodeId));
          assertEquals(CanvasFunctionRunStatus.READY, canvasRunStatus(unrelatedNodeId));
          assertEquals(1, canvasRunWorkCount(unrelatedNodeId));
          status.setRollbackOnly();
        });

    // Rolled-back archive emits no post-commit revocation events.
    assertEquals(
        ThreadExecutionControl.RUNNABLE,
        runtime.getThreadSnapshot(taskId).thread().executionControl());
    assertEquals(1, threadWorkCount(taskId));
    assertEquals(CanvasFunctionRunStatus.READY, canvasRunStatus(nodeId));
    assertEquals(1, canvasRunWorkCount(nodeId));
    assertEquals(CanvasFunctionRunStatus.READY, canvasRunStatus(unrelatedNodeId));
    assertEquals(1, canvasRunWorkCount(unrelatedNodeId));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from agent where id = ? and deleted_at is null",
            Integer.class,
            configuredAgentId));

    agents.deleteAgent(
        actorUserId,
        agents.listAgents(actorUserId).stream()
            .filter(a -> a.getName().equals(AGENT))
            .findFirst()
            .orElseThrow()
            .getId(),
        agentVersion);
    awaitRevocation(taskId, nodeId);

    assertEquals(
        ThreadExecutionControl.STOPPED,
        runtime.getThreadSnapshot(taskId).thread().executionControl());
    assertEquals(0, threadWorkCount(taskId));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from harness_thread_command"
                + " where thread_id = ? and cancelled_at is not null",
            Integer.class,
            taskId));
    assertEquals(CanvasFunctionRunStatus.FAILED, canvasRunStatus(nodeId));
    assertEquals(0, canvasRunWorkCount(nodeId));
    assertEquals(CanvasFunctionRunStatus.READY, canvasRunStatus(unrelatedNodeId));
    assertEquals(1, canvasRunWorkCount(unrelatedNodeId));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from agent where id = ? and deleted_at is null",
            Integer.class,
            configuredAgentId));
  }

  /** 任务终态在首次权威读取之后才写入：await 必须由真实 PostgreSQL 快照失效通知唤醒，在通知轮询间隔（默认 5s）与自身 deadline 之前返回结果。 */
  @Test
  void awaitReturnsResultWokenByRealPostgresSnapshotNotification() throws Exception {
    UUID taskId =
        promptTasks.submit(
            origin,
            configuredAgentId,
            SYSTEM_TEXT,
            List.of(new PluginPromptContent.Text(PROMPT_TEXT)));
    UUID invocationId = PluginPromptTaskService.invocationId(taskId);
    CountDownLatch firstEmptyRead = new CountDownLatch(1);
    AtomicBoolean counted = new AtomicBoolean();
    doAnswer(
            invocation -> {
              Optional<ThreadJoinReceipt> receipt =
                  (Optional<ThreadJoinReceipt>) invocation.callRealMethod();
              if (invocationId.equals(invocation.getArgument(0))
                  && receipt.isEmpty()
                  && counted.compareAndSet(false, true)) {
                firstEmptyRead.countDown();
              }
              return receipt;
            })
        .when(agentTaskService)
        .result(any(UUID.class));

    ExecutorService awaitExecutor = Executors.newSingleThreadExecutor();
    ExecutorService drain = Executors.newSingleThreadExecutor();
    ExecutorService workers =
        new ThreadPoolExecutor(
            2,
            2,
            60,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(32),
            runnable ->
                Thread.ofPlatform()
                    .name("prompt-await-test-worker")
                    .daemon(true)
                    .unstarted(runnable));
    ScheduledExecutorService poll = Executors.newSingleThreadScheduledExecutor();
    HarnessWorkDispatcher dispatcher =
        new HarnessWorkDispatcher(
            UUID.randomUUID(),
            harnessStore,
            new HarnessWorkDispatcherConfig(
                Duration.ofSeconds(30), Duration.ofMillis(20), Duration.ofMillis(20), 16),
            drain,
            workers,
            poll,
            Map.of(
                WorkTargetType.THREAD, threadProcessor::process,
                WorkTargetType.TOOL, toolProcessor::process,
                BuiltinWorkType.MODEL, modelProcessor::process));
    try {
      Future<String> awaited =
          awaitExecutor.submit(
              () -> promptTasks.await(origin, taskId, Duration.ofSeconds(30), () -> true));
      assertTrue(firstEmptyRead.await(5, TimeUnit.SECONDS), "await must read empty result first");
      dispatcher.start();

      assertEquals("prompt snapshot answer", awaited.get(3, TimeUnit.SECONDS));
    } finally {
      dispatcher.stop();
      awaitExecutor.shutdownNow();
      drain.shutdownNow();
      workers.shutdownNow();
      poll.shutdownNow();
    }
  }

  // Keep the model worker disabled while the production Thread processor opens the queued prompt.
  @Test
  void archivingConfiguredPromptAgentStopsAnAlreadyOpenPrompt() throws InterruptedException {
    UUID taskId =
        promptTasks.submit(
            origin,
            configuredAgentId,
            SYSTEM_TEXT,
            List.of(new PluginPromptContent.Text(PROMPT_TEXT)));
    var claim =
        harnessStore.transaction(
            tx ->
                tx.work()
                    .claimNext(
                        WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofMinutes(1), null)
                    .orElseThrow());
    assertEquals(taskId, claim.target().id());
    assertEquals(ThreadProcessResult.COMPLETED, threadProcessor.process(claim));
    var opened = runtime.getThreadSnapshot(taskId);
    assertTrue(opened.queuedCommands().isEmpty());
    assertTrue(opened.entryState().openTurnStart().isPresent());

    long version =
        jdbc.queryForObject(
            "select version from agent where id = ?", Long.class, configuredAgentId);
    agents.deleteAgent(
        actorUserId,
        agents.listAgents(actorUserId).stream()
            .filter(a -> a.getName().equals(AGENT))
            .findFirst()
            .orElseThrow()
            .getId(),
        version);
    awaitRevocation(taskId, nodeId);

    var stopped = runtime.getThreadSnapshot(taskId);
    assertEquals(ThreadExecutionControl.STOPPED, stopped.thread().executionControl());
    assertTrue(stopped.entryState().openTurnStart().isEmpty());
    assertEquals(CanvasFunctionRunStatus.FAILED, canvasRunStatus(nodeId));
    assertEquals(0, canvasRunWorkCount(nodeId));
  }

  @Test
  void submitRollsBackEveryHarnessFactWhenStagedMediaCannotBeConsumed() throws IOException {
    PluginPromptResources.StagedResource staged = stageMedia();
    // 伪造同一个 upload 行的句柄：blob 身份复核必须在接受事务内失败。
    PluginPromptResources.StagedResource forged =
        new PluginPromptResources.StagedResource(staged.uploadId(), UUID.randomUUID());
    int sessions = countAll("harness_session");
    int threads = countAll("harness_thread");
    int commands = countAll("harness_thread_command");
    int joins = countAll("harness_thread_join");
    int refs = countAll("session_blob_ref");
    int entries = countAll("harness_entry");

    assertThrows(
        IllegalArgumentException.class,
        () ->
            promptTasks.submit(
                origin,
                configuredAgentId,
                SYSTEM_TEXT,
                List.of(new PluginPromptContent.Media(forged))));

    // 整体回滚：Session/Thread/Command/Join/Entry/引用都不留痕。
    assertEquals(sessions, countAll("harness_session"));
    assertEquals(threads, countAll("harness_thread"));
    assertEquals(commands, countAll("harness_thread_command"));
    assertEquals(joins, countAll("harness_thread_join"));
    assertEquals(refs, countAll("session_blob_ref"));
    assertEquals(entries, countAll("harness_entry"));
    // 失败不接受也不替插件回收暂存物：upload 仍归插件所有，blob 仍只由该 upload 持有。
    assertEquals(1, count("storage_upload", "id", staged.uploadId()));
    assertEquals(1, unreleasedUploads(staged.uploadId()));
    assertEquals(1L, blobRefCount(staged.blobId()));
  }

  @Test
  void exactReplayOfAcceptedPromptDoesNotReconsumeMedia() throws IOException {
    PluginPromptResources.StagedResource staged = stageMedia();
    UUID taskId =
        promptTasks.submit(
            origin,
            configuredAgentId,
            SYSTEM_TEXT,
            List.of(
                new PluginPromptContent.Text(PROMPT_TEXT), new PluginPromptContent.Media(staged)));
    UUID sessionId = readSessionId(taskId);

    // 持久命令只含 durable-safe 文本与媒体占位，因此可从暂存句柄重建同一条命令并精确比对身份。
    NewThreadCommand durable = durablePromptCommand(staged, taskId);
    ThreadState before = runtime.findThreadState(taskId).orElseThrow();
    ThreadState replayed =
        runtime.spawn(
            taskSpawnRequest(
                sessionId,
                taskId,
                settingsMaterializer.materialize(actorUserId, configuredAgentId, AGENT),
                durable),
            failIfPromptPreflightRuns());

    assertEquals(
        before, replayed, "the same prompt command must replay without touching the Thread row");
    // 回放不重复消费：命令、Session 引用、上传归属都保持接受时的唯一状态。
    assertEquals(1, count("harness_thread", "id", taskId));
    assertEquals(1, count("harness_thread_command", "thread_id", taskId));
    assertEquals(1, count("session_blob_ref", "session_id", sessionId));
    assertEquals(0, unreleasedUploads(staged.uploadId()));
  }

  private UUID agentOwnerUserId() {
    return jdbc.queryForObject("select owner_user_id from agent where name = ?", UUID.class, AGENT);
  }

  private PluginPromptResources.StagedResource stageMedia() throws IOException {
    byte[] png;
    try (InputStream input =
        getClass().getResourceAsStream("/fun/fengwk/kkstudio/platform/storage/media/tiny.png")) {
      png = input.readAllBytes();
    }
    return promptResources.stage(MEDIA_NAME, MEDIA_TYPE, new ByteArrayInputStream(png), png.length);
  }

  /** 按持久形态重建已接受命令：唯一 USER CUSTOM_MESSAGE，内容为前导 reminder、插件文本与媒体占位，身份来自持久命令行。 */
  private NewThreadCommand durablePromptCommand(
      PluginPromptResources.StagedResource staged, UUID taskId) {
    assertEquals(
        1,
        count("harness_thread_command", "thread_id", taskId),
        "the accepted prompt is one command");
    UUID idempotencyKey =
        jdbc.queryForObject(
            "select idempotency_key from harness_thread_command where thread_id = ?",
            UUID.class,
            taskId);
    String durableRequestHash =
        jdbc.queryForObject(
            "select request_hash from harness_thread_command where thread_id = ?",
            String.class,
            taskId);
    AgentMessage message =
        new AgentMessage(
            AgentMessageRole.USER,
            List.of(
                new TextMessageContent(SystemReminder.wrap(SYSTEM_TEXT) + "\n\n"),
                new TextMessageContent(PROMPT_TEXT),
                new TextMessageContent(
                    "<staged-media uploadId="
                        + staged.uploadId()
                        + " blobId="
                        + staged.blobId()
                        + ">")));
    NewThreadCommand rebuilt =
        new NewThreadCommand(
            new CustomMessageCommandPayload(message),
            idempotencyKey,
            ThreadCommandPayloadJsonCodec.requestHash(new CustomMessageCommandPayload(message)));
    assertEquals(
        durableRequestHash,
        rebuilt.requestHash(),
        "the durable prompt command must be exactly rebuildable from the staged media placeholder");
    return rebuilt;
  }

  private static AcceptancePreflight failIfPromptPreflightRuns() {
    return (session, commands, copiedEntries) -> {
      throw new IllegalStateException("a replayed prompt must not run its acceptance preflight");
    };
  }

  /** 与 {@link PluginPromptTaskService} 相同的插件 root 回执任务形态。 */
  private static SpawnRequest taskSpawnRequest(
      UUID sessionId, UUID taskId, BranchSettings settings, NewThreadCommand command) {
    return new SpawnRequest(
        taskId,
        sessionId,
        settings,
        List.of(command),
        null,
        null,
        null,
        false,
        ThreadConstraints.NONE,
        ThreadKind.PLUGIN_TASK,
        JoinDelivery.RECEIPT_ONLY,
        new SpawnRequest.Budget(null, 1, 1, Integer.MAX_VALUE),
        PluginPromptTaskService.invocationId(taskId),
        command.requestHash(),
        "Run plugin prompt",
        null);
  }

  private UUID readSessionId(UUID taskId) {
    return jdbc.queryForObject(
        "select session_id from harness_thread where id = ?", UUID.class, taskId);
  }

  private BranchSettings rootSettings(UUID sessionId) {
    return harnessStore
        .transaction(tx -> tx.entries().loadPageBySession(sessionId, null, Integer.MAX_VALUE))
        .stream()
        .map(Entry::payload)
        .filter(RootPayload.class::isInstance)
        .map(RootPayload.class::cast)
        .map(RootPayload::settings)
        .findFirst()
        .orElseThrow(() -> new AssertionError("the accepted session must carry a ROOT entry"));
  }

  /**
   * 已接受命令的 durable payload：命令在被执行前只以 command 行存在（测试上下文关闭 dispatcher），因此 model-visible 形态由 command
   * 的权威 codec 读回。
   */
  private List<AgentMessageContent> durablePromptContents(UUID taskId) {
    Map<String, Object> row =
        jdbc.queryForMap(
            "select kind, payload::text as payload from harness_thread_command where thread_id = ?",
            taskId);
    var payload =
        assertInstanceOf(
            UserMessageCommandPayload.class,
            new ThreadCommandPayloadJsonCodec()
                .decode(
                    ThreadCommandType.valueOf((String) row.get("kind")),
                    (String) row.get("payload")));
    assertEquals(actorUserId, payload.identity().actorId());
    assertNull(payload.identity().placement());
    return payload.message().contents();
  }

  /** 尚未被请求释放的上传行数：0 表示上传归属已释放（行可能已被后台维护删除）。 */
  private int unreleasedUploads(UUID uploadId) {
    return jdbc.queryForObject(
        "select count(*) from storage_upload where id = ? and cleanup_requested_at is null",
        Integer.class,
        uploadId);
  }

  private long blobRefCount(UUID blobId) {
    return jdbc.queryForObject(
        "select ref_count from storage_blob where id = ?", Long.class, blobId);
  }

  private int count(String table, String column, UUID value) {
    return jdbc.queryForObject(
        "select count(*) from " + table + " where " + column + " = ?", Integer.class, value);
  }

  private int countAll(String table) {
    return jdbc.queryForObject("select count(*) from " + table, Integer.class);
  }

  private void awaitThreadRowLock(int blockerPid) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      jdbc.execute("select pg_stat_clear_snapshot()");
      Boolean blocked =
          jdbc.queryForObject(
              "select exists (select 1 from pg_stat_activity activity"
                  + " where activity.datname = current_database() and activity.state = 'active'"
                  + " and activity.wait_event_type = 'Lock'"
                  + " and activity.query ilike '%harness_thread%'"
                  + " and ? = any(pg_blocking_pids(activity.pid)))",
              Boolean.class, blockerPid);
      if (Boolean.TRUE.equals(blocked)) {
        return;
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("plugin task stop did not wait on the locked Thread row");
  }

  private void awaitPostCommitBarrier() throws Exception {
    FutureTask<Void> barrier = new FutureTask<>(() -> null);
    postCommitDispatcher.submit("PromptTaskAcceptancePostgresIntegrationTest barrier", barrier);
    barrier.get(5, TimeUnit.SECONDS);
  }

  private void awaitRevocation(UUID taskId, UUID nodeId) throws InterruptedException {
    long deadline = System.nanoTime() + REVOCATION_TIMEOUT.toNanos();
    while (System.nanoTime() < deadline) {
      boolean threadStopped =
          runtime.getThreadSnapshot(taskId).thread().executionControl()
              == ThreadExecutionControl.STOPPED;
      boolean threadWorkCleared = threadWorkCount(taskId) == 0;
      boolean canvasRunFailed = canvasRunStatus(nodeId) == CanvasFunctionRunStatus.FAILED;
      boolean canvasWorkCleared = canvasRunWorkCount(nodeId) == 0;
      if (threadStopped && threadWorkCleared && canvasRunFailed && canvasWorkCleared) {
        return;
      }
      Thread.sleep(25);
    }
    assertEquals(
        ThreadExecutionControl.STOPPED,
        runtime.getThreadSnapshot(taskId).thread().executionControl());
    assertEquals(0, threadWorkCount(taskId));
    assertEquals(CanvasFunctionRunStatus.FAILED, canvasRunStatus(nodeId));
    assertEquals(0, canvasRunWorkCount(nodeId));
  }

  private CanvasFunctionRunStatus canvasRunStatus(UUID nodeId) {
    return CanvasFunctionRunStatus.valueOf(
        jdbc.queryForObject(
            "select status from canvas_function_run where node_id = ?", String.class, nodeId));
  }

  private int threadWorkCount(UUID threadId) {
    return jdbc.queryForObject(
        "select count(*) from durable_work where target_kind = 'THREAD' and target_id = ?",
        Integer.class,
        threadId);
  }

  private int canvasRunWorkCount(UUID nodeId) {
    return jdbc.queryForObject(
        "select count(*) from durable_work where target_kind = 'CANVAS_RUN' and target_id = ?",
        Integer.class,
        nodeId);
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class PromptTaskTestPluginConfiguration {

    @Bean
    Plugin promptTaskTestPlugin() {
      return new PromptTaskTestPlugin();
    }

    @Bean
    @Primary
    SkillRelay promptTaskTestSkillRelay() {
      return mock(SkillRelay.class);
    }

    @Bean
    @Primary
    EnvironmentHostQueries promptTaskTestEnvironmentHostQueries() {
      return mock(EnvironmentHostQueries.class);
    }

    @Bean
    @Primary
    SingleModelGateway promptTaskModelGateway() {
      return new SingleModelGateway() {
        @Override
        public ModelGateway.Admission admit(Execution execution) {
          return new ModelGateway.Admitted() {
            @Override
            public ModelGateway.Outcome run(Sink sink) {
              return new ModelGateway.Succeeded(
                  new ProviderCompletion(
                      new ProviderResponse(
                          "prompt snapshot answer",
                          null,
                          List.of(),
                          GenerationStopReason.COMPLETE,
                          new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L),
                          null,
                          null)));
            }

            @Override
            public void close() {}
          };
        }
      };
    }
  }

  private static final class PromptTaskTestPlugin implements Plugin {

    private static final PluginConfigSchema CONFIG_SCHEMA =
        new PluginConfigSchema(
            new InputSchema(
                "Prompt task integration fixture",
                Map.of(PROMPT_AGENT_CONFIG, new StringSchema("Configured prompt Agent UUID")),
                Set.of(PROMPT_AGENT_CONFIG),
                false),
            "{\"promptAgentId\":\"00000000-0000-0000-0000-000000000000\"}",
            Map.of());

    @Override
    public PluginDescriptor descriptor() {
      return new PluginDescriptor(PROMPT_TEST_PLUGIN_ID, "Prompt Task Test", "1.0.0");
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return CONFIG_SCHEMA;
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.None();
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      List<?> contributions = List.of(new FakeCanvasFunctionAdapter());
      return new PluginInstance() {
        @Override
        public <T> List<T> contributions(Class<T> type) {
          return PluginInstance.contributionsOf(type, contributions);
        }

        @Override
        public void close() {}
      };
    }

    @Override
    public Set<String> agentIdFields(PluginConfig config) {
      return Set.of(PROMPT_AGENT_CONFIG);
    }
  }
}
