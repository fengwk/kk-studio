package fun.fengwk.kkstudio.platform.harness.prompt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinOutcome;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinReceipt;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.platform.agenttask.AgentTaskService;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.harness.access.PluginPromptTaskOriginBinding;
import fun.fengwk.kkstudio.platform.harness.task.AgentBranchSettingsMaterializer;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationHub;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationSource;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptContent;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptResources;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Prompt 任务窄端口的宿主实现回归：root join 接受、媒体接收、固定回执观察、取消/超时/中断与 stop 冲突边界。
 *
 * <p>测试意图：任务只用固定 join 的 receipt 判定结果（绝不据最新 head 推测），媒体在接受事务内按捕获位置物化并先 retain 再 release， deadline
 * 前的最终权威读要能兜住丢失的唤醒信号。
 */
class PluginPromptTaskServiceTest {

  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");
  private static final BranchSettings SETTINGS =
      new BranchSettings(
          UUID.nameUUIDFromBytes("worker".getBytes(StandardCharsets.UTF_8)),
          BuiltinExecution.of(
              UUID.nameUUIDFromBytes("model".getBytes(StandardCharsets.UTF_8)), "default"));
  private static final UUID SESSION_ID = UUID.randomUUID();
  private static final UUID UPLOAD_ID = UUID.randomUUID();
  private static final UUID BLOB_ID = UUID.randomUUID();
  private static final UUID ROOT_HEAD_ID = UUID.randomUUID();
  private static final UUID SPACE_ID = UUID.randomUUID();
  private static final UUID ACTOR_ID = UUID.randomUUID();
  private static final UUID AGENT_ID = UUID.randomUUID();
  private static final String PLUGIN_ID = "test.prompt";
  private static final String CONFIG_FINGERPRINT = "a".repeat(64);
  private static final PluginPromptTaskOriginBinding ORIGIN_BINDING =
      new PluginPromptTaskOriginBinding(ACTOR_ID, PLUGIN_ID, 1L, CONFIG_FINGERPRINT, SPACE_ID);
  private static final PluginPromptTaskOrigin ORIGIN =
      new PluginPromptTaskOrigin(UUID.randomUUID(), UUID.randomUUID());

  private HarnessRuntime runtime;
  private AgentBranchSettingsMaterializer materializer;
  private AgentRepository agents;
  private AgentRuntimeReader agentSnapshots;
  private PluginPromptTaskOriginResolver origins;
  private PluginAgentDependencies pluginAgentDependencies;
  private TestInvalidationSource changeSource;
  private StorageUploadService uploadService;
  private SessionBlobRefManager refManager;
  private PluginPromptResourceBridge resources;
  private PluginPromptTaskService service;
  private final Map<UUID, PluginPromptTaskOrigin> taskOrigins = new HashMap<>();

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    runtime = mock(HarnessRuntime.class);
    materializer = mock(AgentBranchSettingsMaterializer.class);
    agents = mock(AgentRepository.class);
    agentSnapshots = mock(AgentRuntimeReader.class);
    origins = mock(PluginPromptTaskOriginResolver.class);
    pluginAgentDependencies = mock(PluginAgentDependencies.class);
    PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    when(transactionManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
    ObjectProvider<HarnessRuntime> runtimes = mock(ObjectProvider.class);
    when(runtimes.getIfAvailable()).thenReturn(runtime);
    // AgentTaskService 只把统一 spawn 的接受结果包装为句柄：测试用窄 mock 表达接受事实。
    AcceptedCommands accepted = mock(AcceptedCommands.class);
    Session acceptedSession = mock(Session.class);
    ThreadState acceptedThread = mock(ThreadState.class);
    when(acceptedSession.id()).thenReturn(SESSION_ID);
    when(acceptedThread.id()).thenReturn(UUID.randomUUID());
    when(accepted.session()).thenReturn(acceptedSession);
    when(accepted.thread()).thenReturn(acceptedThread);
    when(runtime.spawn(any(SpawnRequest.class), any())).thenReturn(accepted);
    Agent agent =
        Agent.builder()
            .id(AGENT_ID)
            .ownerUserId(ACTOR_ID)
            .name("worker")
            .driver(BuiltinExecution.DRIVER)
            .tools(List.of())
            .version(1L)
            .build();
    when(origins.actor(ORIGIN)).thenReturn(ACTOR_ID);
    when(origins.activeBinding(ORIGIN)).thenReturn(ORIGIN_BINDING);
    when(origins.lockActiveBinding(ORIGIN)).thenReturn(ORIGIN_BINDING);
    when(pluginAgentDependencies.matchesPromptAgent(
            ACTOR_ID, PLUGIN_ID, 1L, CONFIG_FINGERPRINT, AGENT_ID))
        .thenReturn(true);
    when(origins.lockAcceptedActor(ORIGIN)).thenReturn(ACTOR_ID);
    when(origins.taskExists(any(UUID.class))).thenReturn(false);
    when(origins.admissionAnchor(any(UUID.class), any(UUID.class)))
        .thenReturn(new PluginPromptTaskOriginResolver.AdmissionAnchor(ROOT_HEAD_ID, 0));
    when(agents.getByIdForUpdate(ACTOR_ID, AGENT_ID)).thenReturn(agent);
    when(materializer.materialize(ACTOR_ID, AGENT_ID, "worker")).thenReturn(SETTINGS);
    when(agentSnapshots.resolve(AGENT_ID, ACTOR_ID, 1L, null))
        .thenReturn(new AgentRuntime(agent, ACTOR_ID, null, null, List.of(), null));
    changeSource = new TestInvalidationSource();
    uploadService = mock(StorageUploadService.class);
    refManager = mock(SessionBlobRefManager.class);
    resources = new PluginPromptResourceBridge(uploadService, refManager);
    service =
        new PluginPromptTaskService(
            new AgentTaskService(runtimes),
            materializer,
            agents,
            agentSnapshots,
            origins,
            pluginAgentDependencies,
            changeSource,
            resources,
            transactionManager);
  }

  private UUID newTaskId() {
    PluginPromptTaskOrigin origin =
        new PluginPromptTaskOrigin(UUID.randomUUID(), UUID.randomUUID());
    when(origins.actor(origin)).thenReturn(ACTOR_ID);
    when(origins.activeBinding(origin)).thenReturn(ORIGIN_BINDING);
    when(origins.lockActiveBinding(origin)).thenReturn(ORIGIN_BINDING);
    when(origins.lockAcceptedActor(origin)).thenReturn(ACTOR_ID);
    when(origins.taskExists(PluginPromptTaskService.taskId(origin))).thenReturn(true);
    UUID taskId = PluginPromptTaskService.taskId(origin);
    taskOrigins.put(taskId, origin);
    return taskId;
  }

  private String awaitTask(UUID taskId, Duration timeout, BooleanSupplier active) {
    PluginPromptTaskOrigin origin = taskOrigins.get(taskId);
    if (origin == null && PluginPromptTaskService.taskId(ORIGIN).equals(taskId)) {
      origin = ORIGIN;
    }
    return service.await(origin, taskId, timeout, active);
  }

  private void stopTask(UUID taskId) {
    service.stop(taskOrigins.get(taskId));
  }

  private static List<PluginPromptContent> textContents() {
    return List.of(new PluginPromptContent.Text("prompt"));
  }

  /** An unknown accepted operation cannot select an Actor's private Agent. */
  @Test
  void submitFailsClosedForUnknownOrigin() {
    PluginPromptTaskOrigin unknown =
        new PluginPromptTaskOrigin(UUID.randomUUID(), UUID.randomUUID());
    when(origins.activeBinding(unknown)).thenThrow(new IllegalStateException("unavailable"));
    assertThrows(
        IllegalStateException.class,
        () -> service.submit(unknown, AGENT_ID, "system", textContents()));
    verify(materializer, never()).materialize(any(), any(), any());
    verify(runtime, never()).spawn(any(), any());
  }

  @Test
  void submitAcceptsSourcePromptAndRootTicketInOneTransaction() {
    // root completion ticket：parent 为空（不投递父消息），但源 prompt 仍必须与 join 原子接受。
    UUID taskId = service.submit(ORIGIN, AGENT_ID, "system", textContents());

    ArgumentCaptor<SpawnRequest> command = ArgumentCaptor.forClass(SpawnRequest.class);
    verify(runtime).spawn(command.capture(), any());

    SpawnRequest target = command.getValue();
    assertEquals(PluginPromptTaskService.taskId(ORIGIN), taskId);
    assertEquals(taskId, target.threadId());
    assertEquals(null, target.parentThreadId());
    assertEquals(null, target.expectedParentHeadEntryId());
    assertEquals(ThreadKind.PLUGIN_TASK, target.kind());
    assertEquals(JoinDelivery.RECEIPT_ONLY, target.delivery());
    assertEquals(PluginPromptTaskService.invocationId(taskId), target.ticketId());
    assertEquals(SETTINGS, target.settings());
    // 唯一命令是携带可信 system reminder 前缀的 USER 消息。
    assertEquals(1, command.getValue().commands().size());
    AgentMessage submitted =
        ((CustomMessageCommandPayload) command.getValue().commands().get(0).payload()).message();
    assertEquals(AgentMessageRole.USER, submitted.role());
    assertEquals(
        "<system-reminder>\nsystem\n</system-reminder>\n\n",
        ((TextMessageContent) submitted.contents().getFirst()).text());
    assertEquals("prompt", ((TextMessageContent) submitted.contents().get(1)).text());
    // 任务句柄与固定 invocation 的已定义派生关系不能随实现重构而改变。
    assertEquals(
        UUID.nameUUIDFromBytes(
            ("kk-studio/harness/oneshot/" + taskId).getBytes(StandardCharsets.UTF_8)),
        PluginPromptTaskService.invocationId(taskId),
        "the durable task handle must preserve its join identity");
    assertEquals(target.requestHash(), command.getValue().commands().get(0).requestHash());
    // Authority and configuration are exact UUIDs from the accepted Canvas operation and plugin
    // config.
    InOrder authorization = inOrder(origins, agents, pluginAgentDependencies, runtime);
    authorization.verify(origins).activeBinding(ORIGIN);
    authorization.verify(origins).lockMembership(ORIGIN_BINDING);
    authorization.verify(agents).getByIdForUpdate(ACTOR_ID, AGENT_ID);
    authorization
        .verify(pluginAgentDependencies)
        .matchesPromptAgent(ACTOR_ID, PLUGIN_ID, 1L, CONFIG_FINGERPRINT, AGENT_ID);
    authorization.verify(origins).lockActiveBinding(ORIGIN);
    authorization.verify(runtime).spawn(any(SpawnRequest.class), any());
    verify(materializer).materialize(ACTOR_ID, AGENT_ID, "worker");
  }

  @Test
  void submitReturnsExistingTaskHandleWithoutAcceptingAnotherTaskOrConsumingMedia() {
    UUID taskId = PluginPromptTaskService.taskId(ORIGIN);
    when(origins.taskExists(taskId)).thenReturn(true);

    UUID returned =
        service.submit(
            ORIGIN,
            AGENT_ID,
            "other system",
            List.of(
                new PluginPromptContent.Media(
                    new PluginPromptResources.StagedResource(UPLOAD_ID, BLOB_ID))));

    assertEquals(taskId, returned);
    InOrder locks = inOrder(origins);
    locks.verify(origins).activeBinding(ORIGIN);
    locks.verify(origins).lockMembership(ORIGIN_BINDING);
    locks.verify(origins).lockActiveBinding(ORIGIN);
    locks.verify(origins).taskExists(taskId);
    verify(materializer, never()).materialize(any(), any(), any());
    verify(runtime, never()).spawn(any(), any());
    verify(uploadService, never()).lockReady(any());
    verify(uploadService, never()).delete(any());
  }

  /** A valid private Agent is still rejected unless the bound plugin config declares its UUID. */
  @Test
  void submitRejectsAgentNotDeclaredByBoundPluginConfiguration() {
    UUID wrongAgentId = UUID.randomUUID();
    Agent wrongAgent =
        Agent.builder()
            .id(wrongAgentId)
            .ownerUserId(ACTOR_ID)
            .name("other-worker")
            .driver(BuiltinExecution.DRIVER)
            .tools(List.of())
            .version(1L)
            .build();
    when(agents.getByIdForUpdate(ACTOR_ID, wrongAgentId)).thenReturn(wrongAgent);

    assertThrows(
        IllegalStateException.class,
        () -> service.submit(ORIGIN, wrongAgentId, "system", textContents()));

    verify(pluginAgentDependencies)
        .matchesPromptAgent(ACTOR_ID, PLUGIN_ID, 1L, CONFIG_FINGERPRINT, wrongAgentId);
    verify(origins, never()).lockActiveBinding(ORIGIN);
    verify(runtime, never()).spawn(any(), any());
  }

  /** 空白 system 文本不得伪造提醒段：提交形态与接受事务内的 durable 形态都不注入。 */
  @Test
  void omitsReminderWhenTrustedSystemTextIsBlank() {
    service.submit(ORIGIN, AGENT_ID, "  ", List.of(new PluginPromptContent.Text("only")));

    ArgumentCaptor<SpawnRequest> command = ArgumentCaptor.forClass(SpawnRequest.class);
    ArgumentCaptor<AcceptancePreflight> preflight =
        ArgumentCaptor.forClass(AcceptancePreflight.class);
    verify(runtime).spawn(command.capture(), preflight.capture());
    AgentMessage submitted =
        ((CustomMessageCommandPayload) command.getValue().commands().get(0).payload()).message();
    assertEquals(1, submitted.contents().size());
    assertEquals("only", ((TextMessageContent) submitted.contents().getFirst()).text());

    NewThreadCommand raw = command.getValue().commands().getFirst();
    List<NewThreadCommand> prepared =
        preflight.getValue().prepare(new Session(SESSION_ID, "h3", NOW), List.of(raw), List.of());
    UserMessageCommandPayload preparedPayload =
        assertInstanceOf(UserMessageCommandPayload.class, prepared.getFirst().payload());
    AgentMessage durable = preparedPayload.message();
    assertEquals(ACTOR_ID, preparedPayload.identity().actorId());
    assertEquals(AGENT_ID, preparedPayload.identity().agent().agentId());
    assertEquals(null, preparedPayload.identity().placement());
    assertEquals(ROOT_HEAD_ID, preparedPayload.identity().acceptedHeadEntryId());
    assertEquals(SPACE_ID, preparedPayload.identity().spaceId());
    assertTrue(preparedPayload.identity().delegationPath().isEmpty());
    assertEquals(1, durable.contents().size());
    assertEquals("only", ((TextMessageContent) durable.contents().getFirst()).text());
  }

  /**
   * 媒体片段在接受事务内物化为 durable RESOURCE：锁定暂存、以权威文件名建内容、Session 先 retain 再 release upload owner，且保持幂等键与请求
   * hash 不变。
   */
  @Test
  void mediaContentIsMaterializedAsDurableResourceAtAcceptTime() {
    PluginPromptResources.StagedResource staged =
        new PluginPromptResources.StagedResource(UPLOAD_ID, BLOB_ID);
    when(uploadService.lockReady(UPLOAD_ID))
        .thenReturn(new StorageUploadService.ReadyUpload(BLOB_ID, "authoritative.png"));

    service.submit(
        ORIGIN,
        AGENT_ID,
        "system",
        List.of(
            new PluginPromptContent.Text("table"),
            new PluginPromptContent.Media(staged),
            new PluginPromptContent.Text("tail")));

    ArgumentCaptor<SpawnRequest> command = ArgumentCaptor.forClass(SpawnRequest.class);
    ArgumentCaptor<AcceptancePreflight> preflight =
        ArgumentCaptor.forClass(AcceptancePreflight.class);
    verify(runtime).spawn(command.capture(), preflight.capture());

    NewThreadCommand raw = command.getValue().commands().getFirst();
    List<NewThreadCommand> prepared =
        preflight.getValue().prepare(new Session(SESSION_ID, "h3", NOW), List.of(raw), List.of());

    assertEquals(1, prepared.size());
    assertEquals(raw.idempotencyKey(), prepared.getFirst().idempotencyKey());
    assertEquals(raw.requestHash(), prepared.getFirst().requestHash());
    UserMessageCommandPayload preparedPayload =
        assertInstanceOf(UserMessageCommandPayload.class, prepared.getFirst().payload());
    AgentMessage durable = preparedPayload.message();
    assertEquals(AGENT_ID, preparedPayload.identity().agent().agentId());
    assertEquals(4, durable.contents().size());
    assertEquals("table", ((TextMessageContent) durable.contents().get(1)).text());
    ResourceMessageContent resource =
        assertInstanceOf(ResourceMessageContent.class, durable.contents().get(2));
    assertEquals(BLOB_ID, resource.blobId());
    assertEquals("authoritative.png", resource.name());
    assertEquals("tail", ((TextMessageContent) durable.contents().get(3)).text());

    InOrder retainThenRelease = inOrder(refManager, uploadService);
    retainThenRelease.verify(refManager).retainRef(SESSION_ID, BLOB_ID);
    retainThenRelease.verify(uploadService).delete(UPLOAD_ID);
  }

  /**
   * Agent version drift fails preflight before staged uploads are consumed or a root identity is
   * frozen.
   */
  @Test
  void changedAgentVersionRejectsAcceptanceBeforeConsumingMedia() {
    Agent changedAgent =
        Agent.builder()
            .id(AGENT_ID)
            .ownerUserId(ACTOR_ID)
            .name("worker")
            .driver(BuiltinExecution.DRIVER)
            .tools(List.of())
            .version(2L)
            .build();
    var initiallySelected = agents.getByIdForUpdate(ACTOR_ID, AGENT_ID);
    when(agents.getByIdForUpdate(ACTOR_ID, AGENT_ID)).thenReturn(initiallySelected, changedAgent);
    PluginPromptResources.StagedResource staged =
        new PluginPromptResources.StagedResource(UPLOAD_ID, BLOB_ID);
    service.submit(ORIGIN, AGENT_ID, "system", List.of(new PluginPromptContent.Media(staged)));

    ArgumentCaptor<SpawnRequest> request = ArgumentCaptor.forClass(SpawnRequest.class);
    ArgumentCaptor<AcceptancePreflight> preflight =
        ArgumentCaptor.forClass(AcceptancePreflight.class);
    verify(runtime).spawn(request.capture(), preflight.capture());
    NewThreadCommand command = request.getValue().commands().getFirst();

    assertThrows(
        IllegalStateException.class,
        () ->
            preflight
                .getValue()
                .prepare(new Session(SESSION_ID, "h3", NOW), List.of(command), List.of()));
    verify(uploadService, never()).lockReady(UPLOAD_ID);
    verify(origins, never()).admissionAnchor(any(UUID.class), any(UUID.class));
  }

  /** A task handle cannot be observed under a different accepted Canvas operation. */
  @Test
  void awaitRejectsTaskFromAnotherOriginBeforeReadingItsReceipt() {
    UUID taskId = newTaskId();
    PluginPromptTaskOrigin foreign =
        new PluginPromptTaskOrigin(UUID.randomUUID(), UUID.randomUUID());

    assertThrows(
        IllegalArgumentException.class,
        () -> service.await(foreign, taskId, Duration.ofSeconds(1), () -> true));
    verify(runtime, never()).projectJoinReceipt(any(UUID.class));
    verify(runtime, never()).getThreadSnapshot(any());
  }

  /** 部署未绑定 Harness runtime 时必须确定性失败，绝不对着空 provider 猜测可用性。 */
  @Test
  @SuppressWarnings("unchecked")
  void failsDeterministicallyWhenHarnessRuntimeIsNotBound() {
    ObjectProvider<HarnessRuntime> missing = mock(ObjectProvider.class);
    when(missing.getIfAvailable()).thenReturn(null);
    PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    when(transactionManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
    PluginPromptTaskService unbound =
        new PluginPromptTaskService(
            new AgentTaskService(missing),
            materializer,
            agents,
            agentSnapshots,
            origins,
            pluginAgentDependencies,
            changeSource,
            resources,
            transactionManager);

    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () -> unbound.submit(ORIGIN, AGENT_ID, "system", textContents()));
    assertEquals("harness runtime is not available in this deployment", failure.getMessage());
    UUID taskId = PluginPromptTaskService.taskId(ORIGIN);
    when(origins.taskExists(taskId)).thenReturn(true);
    assertThrows(
        IllegalStateException.class,
        () -> unbound.await(ORIGIN, taskId, Duration.ofSeconds(1), () -> true));
    assertThrows(IllegalStateException.class, () -> unbound.stop(ORIGIN));
  }

  /** 接受事务只接受本服务产生的唯一 CUSTOM_MESSAGE 批：其它形态必须受控失败，绝不静默改写。 */
  @Test
  void preflightRejectsUnexpectedCommandBatches() {
    service.submit(ORIGIN, AGENT_ID, "system", List.of(new PluginPromptContent.Text("only")));

    ArgumentCaptor<SpawnRequest> command = ArgumentCaptor.forClass(SpawnRequest.class);
    ArgumentCaptor<AcceptancePreflight> preflight =
        ArgumentCaptor.forClass(AcceptancePreflight.class);
    verify(runtime).spawn(command.capture(), preflight.capture());
    NewThreadCommand raw = command.getValue().commands().getFirst();

    assertThrows(
        IllegalStateException.class,
        () ->
            preflight
                .getValue()
                .prepare(new Session(SESSION_ID, "h3", NOW), List.of(raw, raw), List.of()));
  }

  /** 同一内容与同一暂存句柄永远得到同一 request hash；durable 形态不参与 hash。 */
  @Test
  void requestHashIsStableForTheSameContentsAndDiffersFromDurableForm() {
    PluginPromptResources.StagedResource staged =
        new PluginPromptResources.StagedResource(UPLOAD_ID, BLOB_ID);
    List<PluginPromptContent> contents =
        List.of(new PluginPromptContent.Text("table"), new PluginPromptContent.Media(staged));

    when(origins.taskExists(PluginPromptTaskService.taskId(ORIGIN))).thenReturn(false);
    UUID firstTaskId = service.submit(ORIGIN, AGENT_ID, "system", contents);
    UUID replayedTaskId = service.submit(ORIGIN, AGENT_ID, "system", contents);
    assertEquals(firstTaskId, replayedTaskId);

    ArgumentCaptor<SpawnRequest> commands = ArgumentCaptor.forClass(SpawnRequest.class);
    verify(runtime, times(2)).spawn(commands.capture(), any());
    SpawnRequest first = commands.getAllValues().get(0);
    SpawnRequest replay = commands.getAllValues().get(1);
    assertEquals(firstTaskId, first.threadId());
    assertEquals(firstTaskId, replay.threadId());
    assertEquals(first.sessionId(), replay.sessionId());
    assertEquals(first.ticketId(), replay.ticketId());
    assertEquals(
        first.commands().getFirst().idempotencyKey(),
        replay.commands().getFirst().idempotencyKey());
    String firstHash = first.commands().getFirst().requestHash();
    String replayHash = replay.commands().getFirst().requestHash();
    assertEquals(firstHash, replayHash);
    assertNotEquals(
        ThreadCommandPayloadJsonCodec.requestHash(
            new CustomMessageCommandPayload(
                new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("table"))))),
        firstHash,
        "media placeholder must participate in the request hash");
  }

  @Test
  void submitValidatesItsInputsBeforeAcceptance() {
    var missing = new PluginPromptTaskOrigin(UUID.randomUUID(), UUID.randomUUID());
    when(origins.activeBinding(missing))
        .thenThrow(new IllegalStateException("plugin prompt task origin is unavailable"));
    assertThrows(
        IllegalStateException.class,
        () -> service.submit(missing, AGENT_ID, "system", textContents()));
    assertThrows(
        NullPointerException.class, () -> service.submit(ORIGIN, null, "system", textContents()));
    assertThrows(
        NullPointerException.class, () -> service.submit(ORIGIN, AGENT_ID, "system", null));
    assertThrows(
        IllegalArgumentException.class,
        () -> service.submit(ORIGIN, AGENT_ID, "system", List.of()));
    assertThrows(
        NullPointerException.class,
        () ->
            service.submit(ORIGIN, AGENT_ID, "system", Arrays.asList((PluginPromptContent) null)));
    verify(runtime, never()).spawn(any(), any());
  }

  @Test
  void awaitReturnsReceiptReportWithoutReadingAnyThreadHead() {
    // 终态优先：订阅后的首次权威读取已匹配时立即返回，不等待任何信号。
    UUID taskId = newTaskId();
    when(runtime.projectJoinReceipt(PluginPromptTaskService.invocationId(taskId)))
        .thenReturn(Optional.of(receipt(ThreadJoinOutcome.COMPLETED, "final answer", null, null)));

    assertEquals("final answer", awaitTask(taskId, Duration.ofSeconds(1), () -> true));

    verify(runtime).projectJoinReceipt(PluginPromptTaskService.invocationId(taskId));
    // 固定回执即权威事实：绝不读子线程最新 head 去推测结果。
    verify(runtime, never()).getThreadSnapshot(any());
    assertEquals(0, changeSource.activeSubscriptions(taskId), "success must release");
  }

  @Test
  void awaitReReadsOnlyTheFixedReceiptOnSnapshotNotification() throws Exception {
    UUID taskId = newTaskId();
    CountDownLatch firstRead = new CountDownLatch(1);
    AtomicInteger reads = new AtomicInteger();
    when(runtime.projectJoinReceipt(PluginPromptTaskService.invocationId(taskId)))
        .thenAnswer(
            ignored -> {
              if (reads.incrementAndGet() == 1) {
                firstRead.countDown();
                return Optional.empty();
              }
              return Optional.of(receipt(ThreadJoinOutcome.COMPLETED, "later answer", null, null));
            });

    CompletableFuture<String> awaited =
        CompletableFuture.supplyAsync(() -> awaitTask(taskId, Duration.ofSeconds(30), () -> true));
    try {
      changeSource.awaitSubscription(taskId);
      assertTrue(firstRead.await(5, TimeUnit.SECONDS));
      changeSource.notifyChanged(taskId);

      assertEquals("later answer", awaited.get(2, TimeUnit.SECONDS));
      verify(runtime, times(2)).projectJoinReceipt(PluginPromptTaskService.invocationId(taskId));
      verify(runtime, never()).getThreadSnapshot(any());
      assertEquals(0, changeSource.activeSubscriptions(taskId));
    } finally {
      awaited.cancel(true);
    }
  }

  @Test
  void awaitReReadsOnlyTheFixedReceiptOnResyncSignal() throws Exception {
    UUID taskId = newTaskId();
    CountDownLatch firstRead = new CountDownLatch(1);
    AtomicInteger reads = new AtomicInteger();
    when(runtime.projectJoinReceipt(PluginPromptTaskService.invocationId(taskId)))
        .thenAnswer(
            ignored -> {
              if (reads.incrementAndGet() == 1) {
                firstRead.countDown();
                return Optional.empty();
              }
              return Optional.of(receipt(ThreadJoinOutcome.COMPLETED, "resync answer", null, null));
            });

    CompletableFuture<String> awaited =
        CompletableFuture.supplyAsync(() -> awaitTask(taskId, Duration.ofSeconds(30), () -> true));
    try {
      changeSource.awaitSubscription(taskId);
      assertTrue(firstRead.await(5, TimeUnit.SECONDS));
      changeSource.hub.broadcastResync();

      assertEquals("resync answer", awaited.get(2, TimeUnit.SECONDS));
      verify(runtime, times(2)).projectJoinReceipt(PluginPromptTaskService.invocationId(taskId));
      assertEquals(0, changeSource.activeSubscriptions(taskId));
    } finally {
      awaited.cancel(true);
    }
  }

  /** 唤醒信号可能丢失：deadline 前的最终权威读必须发现已匹配的结果，而不是误报 timeout。 */
  @Test
  void awaitFindsResultAtDeadlineWhenWakeSignalWasLost() {
    UUID taskId = newTaskId();
    when(runtime.projectJoinReceipt(PluginPromptTaskService.invocationId(taskId)))
        .thenReturn(Optional.empty())
        .thenReturn(
            Optional.of(receipt(ThreadJoinOutcome.COMPLETED, "recovered answer", null, null)));

    assertEquals("recovered answer", awaitTask(taskId, Duration.ofNanos(1), () -> true));

    verify(runtime, never()).stopRoot(any());
    assertEquals(0, changeSource.activeSubscriptions(taskId));
  }

  /** 非 COMPLETED 只返回受控 outcome：远端详情、凭据与 cause 绝不进入调用方可见错误。 */
  @Test
  void awaitReportsOnlyControlledOutcomeForNonCompletedTerminals() {
    UUID failed = newTaskId();
    when(runtime.projectJoinReceipt(PluginPromptTaskService.invocationId(failed)))
        .thenReturn(
            Optional.of(
                receipt(
                    ThreadJoinOutcome.ERROR,
                    null,
                    "partial",
                    "provider boom https://evil.example/leak")));

    IllegalStateException error =
        assertThrows(
            IllegalStateException.class,
            () -> awaitTask(failed, Duration.ofSeconds(1), () -> true));
    assertTrue(error.getMessage().contains("ERROR"), error.getMessage());
    assertFalse(error.getMessage().contains("provider boom"), error.getMessage());
    assertFalse(error.getMessage().contains("evil.example"), error.getMessage());
    assertEquals(0, changeSource.activeSubscriptions(failed), "failure must release");

    UUID cancelled = newTaskId();
    when(runtime.projectJoinReceipt(PluginPromptTaskService.invocationId(cancelled)))
        .thenReturn(
            Optional.of(receipt(ThreadJoinOutcome.CANCELLED, null, null, "Cancelled by user.")));
    assertThrows(
        IllegalStateException.class, () -> awaitTask(cancelled, Duration.ofSeconds(1), () -> true));
    assertEquals(0, changeSource.activeSubscriptions(cancelled), "cancel outcome must release");

    // 完成但报告为空白：明确失败而不是返回空串。
    UUID blank = newTaskId();
    when(runtime.projectJoinReceipt(PluginPromptTaskService.invocationId(blank)))
        .thenReturn(Optional.of(receipt(ThreadJoinOutcome.COMPLETED, "  ", null, null)));
    assertThrows(
        IllegalStateException.class, () -> awaitTask(blank, Duration.ofSeconds(1), () -> true));
  }

  /** 超时只停止正在等待的任务，并释放订阅。 */
  @Test
  void timeoutStopsOnlyItsOwnThreadAndReleasesSubscription() {
    UUID taskId = newTaskId();
    when(runtime.projectJoinReceipt(PluginPromptTaskService.invocationId(taskId)))
        .thenReturn(Optional.empty());

    assertThrows(
        IllegalStateException.class, () -> awaitTask(taskId, Duration.ofNanos(1), () -> true));

    ArgumentCaptor<UUID> stoppedRoot = ArgumentCaptor.forClass(UUID.class);
    verify(runtime).stopRoot(stoppedRoot.capture());
    assertEquals(taskId, stoppedRoot.getValue());
    assertEquals(
        0, changeSource.activeSubscriptions(taskId), "timeout must release the subscription");
  }

  /** 调用方失活后只结束观察并释放订阅，不停止任务，也不做额外回执读取。 */
  @Test
  void callerInactivityStopsObservingWithoutStoppingTaskOrExtraDurableReads() throws Exception {
    UUID taskId = newTaskId();
    AtomicInteger reads = new AtomicInteger();
    CountDownLatch firstRead = new CountDownLatch(1);
    when(runtime.projectJoinReceipt(PluginPromptTaskService.invocationId(taskId)))
        .thenAnswer(
            invocation -> {
              reads.incrementAndGet();
              firstRead.countDown();
              return Optional.empty();
            });
    AtomicBoolean keepWaiting = new AtomicBoolean(true);
    CompletableFuture<String> awaited =
        CompletableFuture.supplyAsync(
            () -> awaitTask(taskId, Duration.ofSeconds(5), keepWaiting::get));

    assertTrue(firstRead.await(5, TimeUnit.SECONDS));
    keepWaiting.set(false);

    ExecutionException failure =
        assertThrows(ExecutionException.class, () -> awaited.get(5, TimeUnit.SECONDS));
    assertInstanceOf(IllegalStateException.class, failure.getCause());
    assertEquals("prompt task caller is no longer active", failure.getCause().getMessage());
    verify(runtime, never()).stopRoot(any());
    assertEquals(1, reads.get(), "no durable read without an invalidation signal");
    assertEquals(0, changeSource.activeSubscriptions(taskId));
  }

  /** 撤权后即使固定回执已有成功报告，也不停止任务、不读取或返回其内容。 */
  @Test
  void revokedCallerStopsObservingBeforeReadingCompletedReceiptWithoutStoppingTask() {
    UUID taskId = newTaskId();
    when(runtime.projectJoinReceipt(PluginPromptTaskService.invocationId(taskId)))
        .thenReturn(Optional.of(receipt(ThreadJoinOutcome.COMPLETED, "must not leak", null, null)));

    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () -> awaitTask(taskId, Duration.ofSeconds(1), () -> false));

    assertEquals("prompt task caller is no longer active", failure.getMessage());
    verify(runtime, never()).projectJoinReceipt(PluginPromptTaskService.invocationId(taskId));
    verify(runtime, never()).stopRoot(any());
    assertEquals(0, changeSource.activeSubscriptions(taskId));
  }

  @Test
  void interruptionReleasesSubscription() throws Exception {
    UUID taskId = newTaskId();
    when(runtime.projectJoinReceipt(PluginPromptTaskService.invocationId(taskId)))
        .thenReturn(Optional.empty());
    AtomicReference<Throwable> failure = new AtomicReference<>();
    CountDownLatch done = new CountDownLatch(1);
    Thread awaiter =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    awaitTask(taskId, Duration.ofSeconds(5), () -> true);
                  } catch (Throwable error) {
                    failure.set(error);
                  } finally {
                    done.countDown();
                  }
                });
    changeSource.awaitSubscription(taskId);
    awaiter.interrupt();

    assertTrue(done.await(5, TimeUnit.SECONDS));
    assertInstanceOf(IllegalStateException.class, failure.get());
    assertEquals("prompt task observation thread was interrupted", failure.get().getMessage());
    assertEquals(0, changeSource.activeSubscriptions(taskId));
  }

  @Test
  void validatesAwaitInputs() {
    assertThrows(
        NullPointerException.class, () -> awaitTask(null, Duration.ofSeconds(1), () -> true));
    assertThrows(
        IllegalArgumentException.class,
        () -> awaitTask(PluginPromptTaskService.taskId(ORIGIN), Duration.ZERO, () -> true));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            awaitTask(PluginPromptTaskService.taskId(ORIGIN), Duration.ofSeconds(-1), () -> true));
    assertThrows(
        NullPointerException.class,
        () -> awaitTask(PluginPromptTaskService.taskId(ORIGIN), Duration.ofSeconds(1), null));
    // 超出 nano 表示范围的 deadline 必须显式拒绝，而不是溢出成负数后立刻误判 timeout。
    IllegalArgumentException overflow =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                awaitTask(
                    PluginPromptTaskService.taskId(ORIGIN),
                    Duration.ofSeconds(Long.MAX_VALUE / 2),
                    () -> true));
    assertTrue(overflow.getMessage().contains("nanoseconds"), overflow.getMessage());
  }

  /** 缺失任务不调用运行时；存在时先锁定来源，再按根 ID 委托一次。 */
  @Test
  void stopDelegatesOnceForAnExistingTaskAfterLockingItsOrigin() {
    UUID gone = newTaskId();
    when(origins.taskExists(gone)).thenReturn(false);
    stopTask(gone);
    verify(runtime, never()).stopRoot(any());

    UUID live = newTaskId();
    stopTask(live);
    InOrder lockBeforeHarness = inOrder(origins, runtime);
    lockBeforeHarness.verify(origins).lockAcceptedActor(taskOrigins.get(live));
    lockBeforeHarness.verify(origins).taskExists(live);
    lockBeforeHarness.verify(runtime).stopRoot(live);
    verifyNoMoreInteractions(runtime);
  }

  /** 运行时停止失败原样传播，不再次调用停止。 */
  @Test
  void stopPropagatesRuntimeFailureWithoutRetry() {
    UUID taskId = newTaskId();
    DomainException conflict = DomainException.conflict("STOP_REQUEST_ID_REUSED", "reused");
    doThrow(conflict).when(runtime).stopRoot(taskId);

    DomainException thrown = assertThrows(DomainException.class, () -> stopTask(taskId));
    assertEquals(conflict, thrown);
    assertEquals(DomainErrorCode.CONFLICT, thrown.code());
    assertEquals("STOP_REQUEST_ID_REUSED", thrown.reason());
    verify(runtime).stopRoot(taskId);
    verifyNoMoreInteractions(runtime);
  }

  /** 真实 NotificationInvalidationHub 投递通知，并记录存活订阅以断言释放。 */
  private static final class TestInvalidationSource implements NotificationInvalidationSource {
    private final NotificationInvalidationHub hub = new NotificationInvalidationHub();
    private final Map<UUID, Set<Consumer<Event>>> active = new ConcurrentHashMap<>();
    private final Map<UUID, CompletableFuture<Void>> subscribed = new ConcurrentHashMap<>();

    @Override
    public Runnable subscribe(UUID key, Consumer<Event> consumer) {
      Runnable release = hub.subscribe(key, consumer);
      active.computeIfAbsent(key, ignored -> ConcurrentHashMap.newKeySet()).add(consumer);
      subscribed.computeIfAbsent(key, ignored -> new CompletableFuture<>()).complete(null);
      AtomicBoolean released = new AtomicBoolean();
      return () -> {
        if (released.compareAndSet(false, true)) {
          Set<Consumer<Event>> listeners = active.get(key);
          if (listeners != null) {
            listeners.remove(consumer);
          }
          release.run();
        }
      };
    }

    void notifyChanged(UUID key) {
      hub.onNotification(key.toString());
    }

    int activeSubscriptions(UUID key) {
      Set<Consumer<Event>> listeners = active.get(key);
      return listeners == null ? 0 : listeners.size();
    }

    void awaitSubscription(UUID key) throws Exception {
      subscribed
          .computeIfAbsent(key, ignored -> new CompletableFuture<>())
          .get(5, TimeUnit.SECONDS);
    }
  }

  private static ThreadJoinReceipt receipt(
      ThreadJoinOutcome outcome, String report, String partialResult, String error) {
    return new ThreadJoinReceipt(
        UUID.randomUUID(), UUID.randomUUID(), outcome, report, partialResult, error);
  }
}
