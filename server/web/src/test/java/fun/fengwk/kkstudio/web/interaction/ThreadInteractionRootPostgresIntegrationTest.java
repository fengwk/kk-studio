package fun.fengwk.kkstudio.web.interaction;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.schema.ArraySchema;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.ObjectSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.ToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.ToolInputAcceptance;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.TurnToolInputSubmissionCommand;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ContributorBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.history.BuiltinHistoryPayloadMapper;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcherConfig;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionPageDTO;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;
import fun.fengwk.kkstudio.platform.harness.notification.HarnessNotificationChannel;
import fun.fengwk.kkstudio.platform.interaction.InteractionQueryService;
import fun.fengwk.kkstudio.platform.interaction.InteractionService;
import fun.fengwk.kkstudio.web.MuxWebSocketTestClient;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.events.ClientWebSocketHandler;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/**
 * 真实 PostgreSQL + 真实 Runtime + 真实 Tool Processor 上的三级执行树人工交互（approval / ask_user）集成测试。
 *
 * <p>测试意图：只有真实事务、真实祖先链解析、真实 keyset 分页、真实产品归属读与真实 Runtime 写回才能证明交互边界的三件事：
 *
 * <ul>
 *   <li>归属：孙执行（C）的等待调用沿不可变 parent 链汇聚到执行根（R），响应保留原始来源 {@code threadId/sessionId}，与无关执行树严格隔离；
 *   <li>写回：审批/作答只改动 C 自己的 invocation 与 Work，绝不动兄弟/祖先的等待事实；重试幂等、非同答冲突有 durable 证据；
 *   <li>边界：root 的 YOLO 开关不代替用户回答问卷（真实 ToolProcessor 只把 ask_user 冻结为 WAITING_INPUT）。
 * </ul>
 *
 * <p>{@code WAITING_APPROVAL}/{@code WAITING_INPUT} 的冻结通过合法 Store fixture（真实 Runtime 同款
 * READY-&gt;请求等待的 domain transition）构造，不写裸 SQL 绕过不变量；root 问卷场景额外用真实 dispatcher + ToolProcessor 驱动
 * READY ask_user，证明 YOLO 非自动作答。外部模型一律不调用（workers 默认关闭，仅问卷用例启动自持 dispatcher，且 ask_user 不进入 Gateway）。
 */
class ThreadInteractionRootPostgresIntegrationTest extends WebPostgresTestSupport {

  private static final BranchSettings SETTINGS =
      new BranchSettings(
          UUID.fromString("81093e33-bae6-91ab-4afa-a64599475ac4"),
          BuiltinExecution.of(
              UUID.nameUUIDFromBytes("acceptance-stub".getBytes(StandardCharsets.UTF_8)),
              "default"));

  private static final String AGENT = "default-assistant";
  private static final String HASH = "a".repeat(64);
  private static final String ACTOR = "local-user";
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(
          UUID.fromString("00000000-0000-0000-0000-000000000001"), StudioRole.ADMIN);
  private static final int MAX_TURNS = 5;
  private static final int MAX_DEPTH = 3;
  private static final int MAX_CONCURRENT_CHILDREN = 2;
  private static final int MAX_CONCURRENT_THREADS = 8;
  private static final long AWAIT_SECONDS = 60;

  @Autowired private HarnessRuntime runtime;
  @Autowired private HarnessStore store;
  @Autowired private InteractionQueryService queryService;
  @Autowired private InteractionService interactionService;
  @Autowired private HarnessThreadService threadService;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private SpaceRelations chatSpaceRelations;
  @Autowired private HarnessTurnAuthorization turnAuthorization;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private StudioAccountService accounts;
  @Autowired private PostCommitDispatcher postCommitDispatcher;
  @LocalServerPort private int port;
  @Autowired private Clock clock;
  @Autowired private ThreadProcessor threadProcessor;
  @Autowired private ModelProcessor modelProcessor;
  @Autowired private ToolProcessor toolProcessor;
  @Autowired private WebApplicationContext webContext;
  @Autowired private JsonMapper jsonMapper;

  private final List<HarnessWorkDispatcher> testDispatchers = new ArrayList<>();
  private final Map<UUID, TurnIdentity> turnIdentities = new HashMap<>();
  private final List<ExecutorService> testExecutors = new ArrayList<>();

  private Instant previousTime;

  @AfterEach
  void stopTestDispatchers() throws InterruptedException {
    for (HarnessWorkDispatcher dispatcher : testDispatchers) {
      dispatcher.stop();
    }
    testDispatchers.clear();
    for (ExecutorService executor : testExecutors) {
      executor.shutdownNow();
    }
    for (ExecutorService executor : testExecutors) {
      if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
        throw new IllegalStateException("test executor did not terminate: " + executor);
      }
    }
    testExecutors.clear();
  }

  /**
   * ChatSpace 执行根：R 派发 A/B，A 再派发孙 C，问卷冻结在 C。查询 root=R 必须以来源 C 的原始 threadId/sessionId 呈现，并附带
   * rootThreadId=R 与根归属的 ChatSpace source；非根过滤值被拒；另一棵无关执行树（含无产品归属的内部调用）绝不泄漏。
   */
  @Test
  void workspaceRootProjectsGrandchildInteractionAndIsolatesOtherRoots() {
    Tree tree = buildTree();
    UUID workspaceId = bindChatSpace(tree.rootSessionId());
    UUID cInvocation = attachWaiting(tree.c(), true, QUESTIONNAIRE, true);

    // 无产品归属的无关执行树：等待行存在但任何 owner 都无法解析，因此对任何查询都不可见。
    Seed ownerless = seedStandaloneRoot(false, "{}", true, true, false);

    InteractionPageDTO page = queryService.listInteractions(PRINCIPAL, tree.root(), null, 50);
    assertEquals(1, page.getItems().size(), "only the owner-bound grandchild row is visible");
    assertNull(page.getNextCursor());
    InteractionDTO.Input item = input(page.getItems().getFirst());
    assertEquals(cInvocation.toString(), item.toolInvocationId());
    assertEquals(tree.c().toString(), item.threadId(), "source thread stays the grandchild");
    assertEquals(tree.cSessionId().toString(), item.sessionId());
    assertEquals(tree.root().toString(), item.rootThreadId(), "root is the execution root");
    assertEquals("CHAT_SPACE", item.source().getKind());
    assertEquals(workspaceId.toString(), item.source().getId());
    assertEquals("ask_user", item.toolName());
    assertEquals(QUESTIONNAIRE, item.argumentsJson());

    // 执行根是归属事实源：C -> A -> R。
    assertEquals(tree.root(), runtime.findRootThreadId(tree.c()).orElseThrow());

    // 非 canonical 执行根（中间父/自身）以 validation 拒绝，而不是静默返回别的树。
    DomainException notRoot =
        assertThrows(
            DomainException.class,
            () -> queryService.listInteractions(PRINCIPAL, tree.a(), null, 50));
    assertEquals(DomainErrorCode.VALIDATION, notRoot.code());

    // 无关执行根看不到本树的等待行。
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(
                DomainException.class,
                () -> queryService.listInteractions(PRINCIPAL, ownerless.threadId(), null, 50))
            .code());
  }

  /** A newly submitted command appears without a pre-existing per-thread subscription. */
  @Test
  void actorStatusTracksCommittedCommandsOverTheLoggedInConnection() throws Exception {
    var login =
        accounts.login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD);
    UUID root = UUID.randomUUID();
    UUID session = UUID.randomUUID();
    runtime.createSession(
        session, root, "status", SETTINGS, null, ignored -> {}, AcceptancePreflight.IDENTITY);
    bindChatSpace(session);
    TurnIdentity statusTurn = frozenTurnIdentity(root);
    try (var client = HttpClient.newHttpClient()) {
      var request =
          HttpRequest.newBuilder(
                  URI.create("http://localhost:" + port + "/api/harness/actor-threads"))
              .header("Cookie", StudioBrowserSession.COOKIE + "=" + login.token())
              .build();
      var initial = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(200, initial.statusCode());
      assertTrue(jsonMapper.readTree(initial.body()).isEmpty());
      var frames = new InteractionFrames();
      var socket = subscribeList(client, login.token(), frames, "actor-threads");
      try {
        assertEquals("0", frames.next("subscribed").path("cursor").asText());
        runtime.submitTurn(
            new TurnCommand.Start(
                root,
                statusTurn.actorId(),
                UUID.randomUUID(),
                threadState(root).headEntryId(),
                statusTurn.agent().agentId(),
                null,
                AgentMessage.user("status"),
                statusTurn.agent(),
                statusTurn.placement(),
                statusTurn.spaceId()),
            AcceptancePreflight.IDENTITY);
        var event = frames.next("event");
        assertEquals("actor-threads", event.at("/resource/kind").asText());
        assertEquals("changed", event.path("name").asText());
        assertEquals(jsonMapper.createObjectNode(), event.get("data"));
        var current = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, current.statusCode());
        var rows = jsonMapper.readTree(current.body());
        assertEquals(root.toString(), rows.at("/0/threadId").asText());
        assertEquals("RUNNING", rows.at("/0/status").asText());
      } finally {
        socket.abort();
      }
    }
  }

  /** HTTP lists and WebSocket hints share user visibility, including archived spaces. */
  @Test
  void interactionListsAndHintsAreIsolatedByUser() throws Exception {
    var admin =
        accounts.login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD);
    accounts.create("interaction-viewer", "workspace-interaction-test", StudioRole.USER);
    var viewer = accounts.login("interaction-viewer", "workspace-interaction-test");
    var own = seedStandaloneRoot(false, "{}", true, true, false);
    var other = seedStandaloneRoot(false, "{}", true, true, false);
    var plugin = seedStandaloneRoot(false, "{}", true, true, false, null, ThreadKind.PLUGIN_TASK);
    UUID archived = bindChatSpace(own.sessionId());
    var viewerPrincipal = accounts.authenticate(viewer.token()).orElseThrow();
    UUID visible = bindChatSpace(viewerPrincipal, other.sessionId());
    jdbc.update(
        "update chat_space set updated_at = current_timestamp, archived_at = now(), title = 'Archived interaction space' where id = ?",
        archived);

    try (var client = HttpClient.newHttpClient()) {
      var adminPage = getInteractionPage(client, admin.token(), "", 200);
      assertEquals(1, adminPage.get("total").asInt());
      var archivedOwner =
          adminPage
              .get("items")
              .valueStream()
              .filter(item -> own.threadId().toString().equals(item.get("rootThreadId").asText()))
              .findFirst()
              .orElseThrow()
              .get("source");
      assertEquals("CHAT_SPACE", archivedOwner.get("kind").asText());
      assertEquals(archived.toString(), archivedOwner.get("id").asText());
      assertEquals("Chat space", archivedOwner.get("title").asText());
      assertTrue(
          adminPage
              .get("items")
              .valueStream()
              .noneMatch(
                  item -> plugin.threadId().toString().equals(item.get("rootThreadId").asText())));
      getInteractionPage(client, admin.token(), "?rootThreadId=" + plugin.threadId(), 404);
      var viewerPage = getInteractionPage(client, viewer.token(), "", 200);
      assertEquals(1, viewerPage.get("total").asInt());
      assertEquals(1, viewerPage.get("items").size());
      assertEquals(visible.toString(), viewerPage.at("/items/0/source/id").asText());
      getInteractionPage(client, viewer.token(), "?rootThreadId=" + own.threadId(), 404);

      var adminFrames = new InteractionFrames();
      var viewerFrames = new InteractionFrames();
      var adminSocket = subscribeList(client, admin.token(), adminFrames, "interactions");
      var viewerSocket = subscribeList(client, viewer.token(), viewerFrames, "interactions");
      try {
        adminFrames.next("subscribed");
        viewerFrames.next("subscribed");
        // The listener preserves emission order. A visible marker after the two foreign hints
        // proves those hints were filtered without a negative assertion based on sleep.
        notifyInteractions(own.threadId());
        notifyInteractions(plugin.threadId());
        notifyInteractions(other.threadId());
        assertEquals(
            other.threadId().toString(),
            viewerFrames.next("event").at("/data/rootThreadId").asText());
        assertEquals(
            own.threadId().toString(), adminFrames.next("event").at("/data/rootThreadId").asText());
        notifyInteractions(own.threadId());
        assertEquals(
            own.threadId().toString(), adminFrames.next("event").at("/data/rootThreadId").asText());
      } finally {
        adminSocket.abort();
        viewerSocket.abort();
      }
    }
  }

  /**
   * Compare the complete, ordered list against the per-session rule across a scan-page boundary.
   */
  @Test
  void interactionPagesMatchPerSessionVisibility() {
    var viewerId = accounts.create("page-viewer", "interaction-page-test", StudioRole.USER).id();
    var viewer = new StudioPrincipal(viewerId, StudioRole.USER);
    var archived = seedStandaloneRoot(false, "{}", true, true, false);
    UUID archivedSpace = bindChatSpace(archived.sessionId());
    chatSpaces.putMember(PRINCIPAL.userId(), archivedSpace, viewerId, Role.MEMBER);
    jdbc.update(
        "update chat_space set updated_at = current_timestamp, archived_at = now() where id = ?",
        archivedSpace);

    var nonMember = seedStandaloneRoot(false, "{}", true, true, false);
    bindChatSpace(nonMember.sessionId());
    var removedMember = seedStandaloneRoot(false, "{}", true, true, false);
    UUID removedSpace = bindChatSpace(removedMember.sessionId());
    chatSpaces.putMember(PRINCIPAL.userId(), removedSpace, viewerId, Role.MEMBER);
    chatSpaces.removeMember(PRINCIPAL.userId(), removedSpace, viewerId);
    var unplaced = seedStandaloneRoot(false, "{}", true, true, false);

    var member = seedStandaloneRoot(false, "{}", true, true, false);
    UUID memberSpace = bindChatSpace(member.sessionId());
    chatSpaces.putMember(PRINCIPAL.userId(), memberSpace, viewerId, Role.MEMBER);
    var candidates = new ArrayList<>(List.of(archived, nonMember, removedMember, unplaced, member));
    for (int position = 1; position < 200; position++) {
      var seed = seedStandaloneRoot(false, "{}", true, true, false);
      candidates.add(seed);
      jdbc.update(
          """
          insert into chat_space_item (
              space_id, session_id, position, environment_id, cwd, created_by_user_id
          ) select space_id, ?, ?, environment_id, cwd, created_by_user_id
            from chat_space_item where session_id = ?
          """,
          seed.sessionId(),
          position,
          member.sessionId());
    }

    // Reconstruct the old placement + membership rule independently of the batched join.
    var expected =
        candidates.stream()
            .filter(
                seed ->
                    chatSpaceRelations
                        .placement(ItemKind.SESSION, seed.sessionId())
                        .filter(
                            placement ->
                                chatSpaceRelations
                                    .membership(placement.spaceId(), viewerId)
                                    .isPresent())
                        .isPresent())
            .map(seed -> seed.threadId().toString())
            .toList();
    assertEquals(201, expected.size());
    assertEquals(archived.threadId().toString(), expected.getFirst());

    var actual = new ArrayList<String>();
    String cursor = null;
    for (int pageNumber = 0; pageNumber < 3; pageNumber++) {
      var page = queryService.listInteractions(viewer, null, cursor, 100);
      assertEquals(expected.size(), page.getTotal());
      assertEquals(pageNumber < 2 ? 100 : 1, page.getItems().size());
      page.getItems().stream().map(InteractionDTO::rootThreadId).forEach(actual::add);
      cursor = page.getNextCursor();
      if (pageNumber < 2) {
        assertNotNull(cursor);
      }
    }
    assertNull(cursor);
    assertEquals(expected, actual);

    jdbc.update("update studio_user set disabled_at = now() where id = ?", viewerId);
    var disabled = queryService.listInteractions(viewer, null, null, 100);
    assertEquals(0, disabled.getTotal());
    assertTrue(disabled.getItems().isEmpty());
    assertNull(disabled.getNextCursor());
  }

  /**
   * Reopened subscriptions expose only the summary; a ledger-only ACK refreshes the same version.
   */
  @Test
  void visibleMemberGetsExitSnapshotsButOnlyOriginalActorCanAbandon() throws Exception {
    var tree = buildTree();
    UUID threadId = tree.root();
    UUID space = bindChatSpace(tree.rootSessionId());
    accounts.create("exit-viewer", "exit-viewer-test", StudioRole.USER);
    var login = accounts.login("exit-viewer", "exit-viewer-test");
    var viewer = accounts.authenticate(login.token()).orElseThrow();
    chatSpaces.putMember(PRINCIPAL.userId(), space, viewer.userId(), Role.MEMBER);
    UUID toolId = attachWaiting(threadId, false, "{}", true);
    UUID startId = toolInvocation(toolId).turnStartEntryId();
    List<ExecutionExitFact> exits =
        store.transaction(
            tx -> {
              tx.threads().lock(threadId).orElseThrow();
              return List.of(
                  registerExit(tx, threadId, startId, toolId, 1),
                  registerExit(tx, threadId, startId, toolId, 2));
            });
    long stoppedVersion =
        runtime
            .stopTurn(
                TurnControlCommands.stop(
                    runtime,
                    new StopCommand(threadId, UUID.randomUUID(), threadState(threadId).version())))
            .thread()
            .version();
    var visible = threadService.getSnapshot(viewer, threadId, null).getUnconfirmedExecutions();
    assertEquals(2, visible.size());
    assertTrue(visible.stream().allMatch(exit -> exit.getExpectedVersion() == stoppedVersion));

    try (var client = HttpClient.newHttpClient()) {
      var socket =
          MuxWebSocketTestClient.connect(
              client,
              URI.create("ws://localhost:" + port + ClientWebSocketHandler.PATH),
              StudioBrowserSession.COOKIE + "=" + login.token(),
              "http://localhost:" + port);
      try {
        var frames = new InteractionFrames();
        frames.attach(socket);
        socket.sendText(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
                + threadId
                + "\"}}");
        frames.next("subscribed");
        var initial = frames.nextSnapshot();
        var initialExits = initial.path("unconfirmedExecutions");
        assertEquals(2, initialExits.size());
        var confirmed = exits.getFirst();
        var abandoned = exits.getLast();
        var target =
            initialExits
                .valueStream()
                .filter(
                    exit ->
                        abandoned
                            .executionId()
                            .toString()
                            .equals(exit.path("executionId").asText()))
                .findFirst()
                .orElseThrow();
        assertEquals(
            Set.of("executionId", "kind", "registeredAt", "turnId", "actorId", "expectedVersion"),
            Set.copyOf(target.propertyNames()));
        assertEquals("TOOL", target.path("kind").asText());
        assertEquals(abandoned.registeredAt().toEpochMilli(), target.path("registeredAt").asLong());
        assertEquals(turnId(toolId).toString(), target.path("turnId").asText());
        assertEquals(PRINCIPAL.userId().toString(), target.path("actorId").asText());
        assertEquals(Long.toString(stoppedVersion), target.path("expectedVersion").textValue());

        store.transaction(
            tx -> {
              tx.threads().lock(threadId).orElseThrow();
              tx.exits()
                  .confirm(confirmed, ExecutionExitState.STUDIO_EXITED, tx.now())
                  .orElseThrow();
              return null;
            });
        var afterAck = frames.nextSnapshot();
        assertEquals(initial.path("version"), afterAck.path("version"));
        var remaining = afterAck.path("unconfirmedExecutions");
        assertEquals(1, remaining.size());
        assertEquals(target, remaining.get(0));
        long version = remaining.get(0).path("expectedVersion").asLong();
        assertEquals(
            DomainErrorCode.NOT_FOUND,
            assertThrows(
                    DomainException.class,
                    () ->
                        threadService.abandonExecution(
                            viewer, threadId, abandoned.executionId(), version))
                .code());
        assertEquals(
            1, threadService.getSnapshot(viewer, threadId, null).getUnconfirmedExecutions().size());
        assertTrue(
            threadService
                .abandonExecution(PRINCIPAL, threadId, abandoned.executionId(), version)
                .getUnconfirmedExecutions()
                .isEmpty());
        assertEquals(0, frames.nextSnapshot().path("unconfirmedExecutions").size());
      } finally {
        socket.abort();
      }
    }
  }

  private static ExecutionExitFact registerExit(
      HarnessStore.Transaction tx, UUID threadId, UUID startId, UUID toolId, int attempt) {
    return ExecutionExitLedger.register(
        tx,
        tx.nextId(),
        threadId,
        toolId,
        attempt,
        tx.nextId(),
        ExecutionExitKind.TOOL,
        null,
        null,
        startId);
  }

  private JsonNode getInteractionPage(HttpClient client, String token, String query, int expected)
      throws Exception {
    var request =
        HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/api/harness/interactions" + query))
            .header("Cookie", StudioBrowserSession.COOKIE + "=" + token)
            .build();
    var response = client.send(request, HttpResponse.BodyHandlers.ofString());
    assertEquals(expected, response.statusCode(), response.body());
    return jsonMapper.readTree(response.body());
  }

  private MuxWebSocketTestClient subscribeList(
      HttpClient client, String token, InteractionFrames frames, String resource) throws Exception {
    MuxWebSocketTestClient socket =
        MuxWebSocketTestClient.connect(
            client,
            URI.create("ws://localhost:" + port + ClientWebSocketHandler.PATH),
            StudioBrowserSession.COOKIE + "=" + token,
            "http://localhost:" + port);
    frames.attach(socket);
    socket.sendText("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"" + resource + "\"}}");
    return socket;
  }

  private void notifyInteractions(UUID root) {
    jdbc.queryForList(
        "select pg_notify(?, ?)", HarnessNotificationChannel.TOOL_INTERACTION, root.toString());
  }

  private final class InteractionFrames {
    private MuxWebSocketTestClient client;

    void attach(MuxWebSocketTestClient client) {
      this.client = client;
    }

    JsonNode nextSnapshot() throws Exception {
      JsonNode event = next("event");
      assertEquals("snapshot", event.path("name").asText());
      return event.path("data");
    }

    JsonNode next(String type) throws Exception {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (System.nanoTime() < deadline) {
        var frame = jsonMapper.readTree(client.nextText());
        if (type.equals(frame.path("type").asText())
            || "error".equals(frame.path("type").asText())) {
          assertEquals(type, frame.path("type").asText(), frame.toString());
          return frame;
        }
      }
      throw new AssertionError("Missing " + type + " frame");
    }
  }

  /** root 过滤 + keyset 分页：同一执行根下跨 C/B/A 三个节点的等待行必须全部收敛，即便每页只取一条也不能漏；插在中间的无归属等待行不得打乱游标。 */
  @Test
  void rootFilterPaginationNeverDropsWaitingSiblings() {
    Tree tree = buildTree();
    bindChatSpace(tree.rootSessionId());
    UUID cInvocation = attachWaiting(tree.c(), true, QUESTIONNAIRE, true);
    // 无归属行创建时间插在 C 与 B 之间：它会被归属过滤，但游标仍必须继续前进。
    seedStandaloneRoot(false, "{}", true, true, false);
    UUID bInvocation = attachWaiting(tree.b(), false, "{}", true);
    UUID aInvocation = attachWaiting(tree.a(), false, "{}", true);

    for (int limit = 1; limit <= 3; limit++) {
      List<InteractionDTO> collected = drain(tree.root(), limit);
      Set<String> ids = new HashSet<>();
      for (InteractionDTO dto : collected) {
        ids.add(manualInvocationId(dto));
        assertEquals(tree.root().toString(), dto.rootThreadId());
      }
      assertEquals(
          Set.of(cInvocation.toString(), bInvocation.toString(), aInvocation.toString()),
          ids,
          "limit " + limit + " must collect every waiting sibling exactly once");
      assertEquals(3, collected.size(), "no duplicate rows across pages at limit " + limit);
    }
  }

  /**
   * 审批只写回 C：A 与 R 上的等待审批、版本与 Work 完全不受影响；同一 decisionId 重放不产生第二次持久化，改判则类型化冲突。 派发关系（C 的 join parent
   * 仍是 A）不因根归属的人工审批被改写。
   */
  @Test
  void approvalDecisionWritesBackOnlyToTheGrandchildInvocation() throws Exception {
    Tree tree = buildTree();
    UUID workspaceId = bindChatSpace(tree.rootSessionId());
    UUID cInvocation = attachWaiting(tree.c(), false, "{}", true);
    UUID aInvocation = attachWaiting(tree.a(), false, "{}", true);
    UUID rInvocation = attachWaiting(tree.root(), false, "{}", true);
    long aVersionBefore = threadState(tree.a()).version();
    long rVersionBefore = threadState(tree.root()).version();
    Instant aUpdatedBefore = toolInvocation(aInvocation).updatedAt();
    Instant rUpdatedBefore = toolInvocation(rInvocation).updatedAt();
    long cThreadVersion = threadState(tree.c()).version();

    UUID decisionId = UUID.randomUUID();
    ToolInvocation decided =
        interactionService.decideApproval(
            PRINCIPAL,
            approvalCommand(
                turnId(cInvocation),
                tree.c(),
                cInvocation,
                ToolApprovalDecision.ALLOWED,
                decisionId,
                ACTOR,
                null));
    assertEquals(ToolApprovalDecision.ALLOWED, decided.approval().decision());
    assertEquals(decisionId, decided.approval().decisionId());
    assertEquals(PRINCIPAL.userId().toString(), decided.approval().actor());
    assertEquals(
        cThreadVersion + 1,
        threadState(tree.c()).version(),
        "deciding the grandchild touches exactly its own thread version once");
    assertTrue(
        hasWork(WorkTargetType.TOOL, cInvocation),
        "an ALLOW decision requests TOOL work for the decided invocation");

    // 兄弟/祖先的等待事实、thread 版本与 Work 不被误决策。
    assertEquals(ToolInvocationStatus.WAITING_APPROVAL, toolInvocation(aInvocation).status());
    assertNull(toolInvocation(aInvocation).approval().decision());
    assertEquals(ToolInvocationStatus.WAITING_APPROVAL, toolInvocation(rInvocation).status());
    assertNull(toolInvocation(rInvocation).approval().decision());
    assertEquals(aVersionBefore, threadState(tree.a()).version());
    assertEquals(rVersionBefore, threadState(tree.root()).version());
    assertEquals(aUpdatedBefore, toolInvocation(aInvocation).updatedAt());
    assertEquals(rUpdatedBefore, toolInvocation(rInvocation).updatedAt());
    assertFalse(hasWork(WorkTargetType.TOOL, aInvocation));
    assertFalse(hasWork(WorkTargetType.TOOL, rInvocation));

    // 同 decisionId 精确重放：不 bump 版本、不重复请求 Work。
    long versionAfterDecision = threadState(tree.c()).version();
    ToolInvocation replayed =
        interactionService.decideApproval(
            PRINCIPAL,
            approvalCommand(
                turnId(cInvocation),
                tree.c(),
                cInvocation,
                ToolApprovalDecision.ALLOWED,
                decisionId,
                ACTOR,
                null));
    assertEquals(decisionId, replayed.approval().decisionId());
    assertEquals(
        versionAfterDecision,
        threadState(tree.c()).version(),
        "an exact approval replay must not touch durable state again");

    // 改判被类型化拒绝。
    DomainException conflict =
        assertThrows(
            DomainException.class,
            () ->
                interactionService.decideApproval(
                    PRINCIPAL,
                    approvalCommand(
                        turnId(cInvocation),
                        tree.c(),
                        cInvocation,
                        ToolApprovalDecision.DENIED,
                        decisionId,
                        ACTOR,
                        "no")));
    assertEquals(DomainErrorCode.CONFLICT, conflict.code());
    assertEquals(HarnessConflictReason.APPROVAL_DECISION_MISMATCH.name(), conflict.reason());

    // 审批不会改写 C 的直接派发边界；撤权止动前，Join 仍以 A 为父。
    assertEquals(tree.a(), joinParentOf(tree.c()));

    // 即使是精确重放，撤权后也不得返回已持久化的审批回执。
    var successor =
        accounts.create(
            "interaction-space-owner", "interaction-space-owner-password", StudioRole.USER);
    chatSpaces.putMember(PRINCIPAL.userId(), workspaceId, successor.id(), Role.OWNER);
    chatSpaces.removeMember(PRINCIPAL.userId(), workspaceId, PRINCIPAL.userId());
    FutureTask<Void> barrier = new FutureTask<>(() -> null);
    postCommitDispatcher.submit("ThreadInteractionRootPostgresIntegrationTest barrier", barrier);
    barrier.get(5, TimeUnit.SECONDS);
    // Revocation may stop the active tree; the rejected replay itself must not write.
    long versionAfterRevocation = threadState(tree.c()).version();
    DomainException revoked =
        assertThrows(
            DomainException.class,
            () ->
                interactionService.decideApproval(
                    PRINCIPAL,
                    approvalCommand(
                        turnId(cInvocation),
                        tree.c(),
                        cInvocation,
                        ToolApprovalDecision.ALLOWED,
                        decisionId,
                        ACTOR,
                        null)));
    assertEquals(DomainErrorCode.NOT_FOUND, revoked.code());
    assertEquals(versionAfterRevocation, threadState(tree.c()).version());
  }

  /** 作答只写回 C：接受产生 durable 回执并请求 C 自己的 THREAD Work；同 submissionId+actor+答案重放不产生第二次持久化；同身份改答案冲突。 */
  @Test
  void askUserSubmissionWritesBackOnlyToTheGrandchildInvocationAndIsIdempotent() {
    Tree tree = buildTree();
    UUID workspaceId = bindChatSpace(tree.rootSessionId());
    UUID cInvocation = attachWaiting(tree.c(), true, QUESTIONNAIRE, true);
    long cVersionBefore = threadState(tree.c()).version();

    UUID submissionId = UUID.randomUUID();
    List<List<String>> answers =
        List.of(List.of("stable"), List.of("typed-routing", "stop-boundary"));
    ToolInputAcceptance accepted =
        interactionService.submitInput(
            PRINCIPAL,
            inputCommand(
                PRINCIPAL.userId(),
                turnId(cInvocation),
                tree.c(),
                cInvocation,
                submissionId,
                ACTOR,
                false,
                answers));
    assertEquals(tree.c(), accepted.threadId());
    assertEquals(cInvocation, accepted.toolInvocationId());
    assertEquals(submissionId, accepted.receipt().submissionId());
    assertEquals(PRINCIPAL.userId().toString(), accepted.receipt().actor());
    assertFalse(accepted.materialized());
    assertEquals(ToolInvocationStatus.SUCCEEDED, toolInvocation(cInvocation).status());
    assertNotNull(toolInvocation(cInvocation).inputReceipt());
    assertEquals(
        cVersionBefore + 1,
        threadState(tree.c()).version(),
        "accepting the answer touches exactly the grandchild thread version once");
    assertTrue(hasWork(WorkTargetType.THREAD, tree.c()));

    // 精确重放：同身份与同答案不再次写入。
    long versionAfterAccept = threadState(tree.c()).version();
    ToolInputAcceptance replayed =
        interactionService.submitInput(
            PRINCIPAL,
            inputCommand(
                PRINCIPAL.userId(),
                turnId(cInvocation),
                tree.c(),
                cInvocation,
                submissionId,
                ACTOR,
                false,
                answers));
    assertEquals(submissionId, replayed.receipt().submissionId());
    assertEquals(versionAfterAccept, threadState(tree.c()).version());

    // 另一个有权限的成员也不能重放原用户提交，即使提交 ID 和答案完全相同。
    var otherMember =
        accounts.create("another-answerer", "workspace-interaction-test", StudioRole.USER);
    chatSpaces.putMember(PRINCIPAL.userId(), workspaceId, otherMember.id(), Role.MEMBER);
    var otherPrincipal = new StudioPrincipal(otherMember.id(), StudioRole.USER);
    DomainException otherActor =
        assertThrows(
            DomainException.class,
            () ->
                interactionService.submitInput(
                    otherPrincipal,
                    inputCommand(
                        otherPrincipal.userId(),
                        turnId(cInvocation),
                        tree.c(),
                        cInvocation,
                        submissionId,
                        PRINCIPAL.userId().toString(),
                        false,
                        answers)));
    assertEquals(DomainErrorCode.NOT_FOUND, otherActor.code());
    assertEquals("RESOURCE_NOT_FOUND", otherActor.reason());
    assertEquals(versionAfterAccept, threadState(tree.c()).version());

    // 同 submissionId 但不同（且合法的）答案：冲突，不改写已接受事实。
    DomainException changedAnswers =
        assertThrows(
            DomainException.class,
            () ->
                interactionService.submitInput(
                    PRINCIPAL,
                    inputCommand(
                        PRINCIPAL.userId(),
                        turnId(cInvocation),
                        tree.c(),
                        cInvocation,
                        submissionId,
                        ACTOR,
                        false,
                        List.of(List.of("canary"), List.of("typed-routing")))));
    assertEquals(DomainErrorCode.CONFLICT, changedAnswers.code());
    assertEquals(HarnessConflictReason.INPUT_SUBMISSION_MISMATCH.name(), changedAnswers.reason());

    // 相同答案但不同 submissionId：仍属于“已被其他提交作答”。
    DomainException otherSubmission =
        assertThrows(
            DomainException.class,
            () ->
                interactionService.submitInput(
                    PRINCIPAL,
                    inputCommand(
                        PRINCIPAL.userId(),
                        turnId(cInvocation),
                        tree.c(),
                        cInvocation,
                        UUID.randomUUID(),
                        ACTOR,
                        false,
                        answers)));
    assertEquals(DomainErrorCode.CONFLICT, otherSubmission.code());
    assertEquals(HarnessConflictReason.INPUT_SUBMISSION_MISMATCH.name(), otherSubmission.reason());

    assertEquals(tree.a(), joinParentOf(tree.c()));
  }

  /**
   * root 打开 YOLO 也不代替用户回答问卷：真实 ToolProcessor 把 READY 的内置 ask_user 冻结为 WAITING_INPUT，既不进入 Gateway
   * 也不写回执。
   */
  @Test
  void yoloEnabledRootNeverAutoAnswersAskUser() {
    jdbc.update("update agent set tools=array['ask_user','shell'] where id=?", SETTINGS.agentId());
    Seed seed = seedStandaloneRoot(true, QUESTIONNAIRE, false, true, true);
    UUID workspaceId = bindChatSpace(seed.sessionId());

    // 前置事实：根 YOLO = ENABLE，问卷调用仍是 READY 且已有 TOOL Work（尚未被处理）。
    assertTrue(threadState(seed.threadId()).yoloEnabled());
    assertEquals(ToolInvocationStatus.READY, toolInvocation(seed.invocationId()).status());
    assertTrue(hasWork(WorkTargetType.TOOL, seed.invocationId()));

    startTestDispatcher();

    awaitTrue(
        () -> toolInvocation(seed.invocationId()).status() == ToolInvocationStatus.WAITING_INPUT,
        "the real ToolProcessor must freeze ask_user instead of auto-answering it");
    ToolInvocation frozen = toolInvocation(seed.invocationId());
    // YOLO 没有把它自动放行/执行，也没有伪造回执。
    assertNull(frozen.approval());
    assertNull(frozen.inputReceipt());
    assertNull(frozen.result());
    assertTrue(threadState(seed.threadId()).yoloEnabled());

    InteractionPageDTO page = queryService.listInteractions(PRINCIPAL, seed.threadId(), null, 50);
    assertEquals(1, page.getItems().size());
    InteractionDTO.Input item = input(page.getItems().getFirst());
    assertEquals(seed.invocationId().toString(), item.toolInvocationId());
    assertEquals(seed.threadId().toString(), item.rootThreadId());
    assertEquals(seed.threadId().toString(), item.threadId());
    assertEquals("CHAT_SPACE", item.source().getKind());
    assertEquals(workspaceId.toString(), item.source().getId());
  }

  /**
   * 环境等待投影（聚合 / 分页 / total / 恢复）：同一执行根下两个带环境亲和性的 READY TOOL 调用只呈现一个分组并计数 2；另一根、另一环境的待领取调用各自独立 分组；按
   * keyset 游标跨页不重不漏，{@code total} 恒为全部可见分组（而非首页长度）；环境获得有效 READY 连接租约后分组立即消失，租约自然过期后重新出现，
   * 全程不依赖任何写事件或新的持久等待状态。
   */
  @Test
  void environmentWaitAggregatesOfflineInvocationsAndRecoversWhenEnvironmentBecomesReady() {
    UUID firstEnvironmentId = bindEnvironment("wa-env-a-" + UUID.randomUUID());
    UUID secondEnvironmentId = bindEnvironment("wa-env-b-" + UUID.randomUUID());
    UUID emptyEnvironmentId = bindEnvironment("wa-env-empty-" + UUID.randomUUID());

    // 执行根 R1：Workspace 归属，两个不同深度的 READY TOOL 调用冻结同一环境 -> 一个分组计数 2。
    Tree tree = buildTree();
    UUID workspaceId = bindChatSpace(tree.rootSessionId());
    UUID firstInvocationId = attachEnvironmentWait(tree.c(), EnvironmentId.of(firstEnvironmentId));

    // 执行根 R2：独立根，同一环境 -> 另一个分组计数 1。
    Seed second =
        seedStandaloneRoot(false, "{}", false, false, true, EnvironmentId.of(firstEnvironmentId));
    bindChatSpace(second.sessionId());
    // R1 的第二个调用排在 R2 后面，原始调用以 limit=1 分页会错误拆分 R1。
    UUID secondInvocationId = attachEnvironmentWait(tree.b(), EnvironmentId.of(firstEnvironmentId));
    jdbc.update(
        """
        update harness_tool_invocation
        set created_at = statement_timestamp() - case id
          when ?::uuid then interval '3 seconds'
          when ?::uuid then interval '2 seconds'
          else interval '1 second'
        end
        where id in (?::uuid, ?::uuid, ?::uuid)
        """,
        firstInvocationId,
        second.invocationId(),
        firstInvocationId,
        second.invocationId(),
        secondInvocationId);
    Instant firstRepresentativeCreatedAt = toolInvocation(firstInvocationId).createdAt();
    assertTrue(
        firstRepresentativeCreatedAt.isBefore(toolInvocation(second.invocationId()).createdAt()));
    assertTrue(
        toolInvocation(second.invocationId())
            .createdAt()
            .isBefore(toolInvocation(secondInvocationId).createdAt()));

    var waitingTool =
        threadService
            .getSnapshot(PRINCIPAL, second.threadId(), null)
            .getToolInvocations()
            .getFirst();
    assertEquals(firstEnvironmentId.toString(), waitingTool.getRequiredEnvironmentId());
    assertTrue(waitingTool.isWaitingForEnvironment());

    // 执行根 R3：独立根，另一环境 -> 第三个分组。
    Seed third =
        seedStandaloneRoot(false, "{}", false, false, true, EnvironmentId.of(secondEnvironmentId));
    bindChatSpace(third.sessionId());

    // 执行根 R4：无产品归属的独立根，拥有同环境待领取调用但任何 owner 都无法解析 -> 永不暴露、也不计入 total。
    Seed ownerless =
        seedStandaloneRoot(false, "{}", false, false, true, EnvironmentId.of(secondEnvironmentId));

    // 在线环境（无任何待领取调用）不得凭空产生分组。
    markEnvironmentReady(emptyEnvironmentId, UUID.randomUUID());

    List<InteractionDTO> all = drain(null, 2);
    assertEquals(3, all.size(), "only owner-bound (root, environment) groups are visible");
    assertEnvironmentWait(
        all.get(0),
        tree.root(),
        firstEnvironmentId,
        2,
        firstRepresentativeCreatedAt,
        "CHAT_SPACE",
        workspaceId.toString());
    assertEnvironmentWait(
        all.get(1), second.threadId(), firstEnvironmentId, 1, null, "CHAT_SPACE", null);
    assertEnvironmentWait(
        all.get(2), third.threadId(), secondEnvironmentId, 1, null, "CHAT_SPACE", null);
    assertEquals(
        Set.of(tree.root().toString(), second.threadId().toString(), third.threadId().toString()),
        all.stream().map(InteractionDTO::rootThreadId).collect(Collectors.toSet()));
    List<InteractionDTO> singlePages = drain(null, 1);
    assertEquals(3, singlePages.size());
    assertEnvironmentWait(
        singlePages.getFirst(),
        tree.root(),
        firstEnvironmentId,
        2,
        firstRepresentativeCreatedAt,
        "CHAT_SPACE",
        workspaceId.toString());
    assertFalse(
        all.stream().anyMatch(item -> ownerless.threadId().toString().equals(item.rootThreadId())));

    // total 是同过滤条件下的真实可见分组数，而不是首页长度。
    InteractionPageDTO firstPage = queryService.listInteractions(PRINCIPAL, null, null, 2);
    assertEquals(2, firstPage.getItems().size());
    assertEquals(3, firstPage.getTotal());
    assertNotNull(firstPage.getNextCursor());
    InteractionPageDTO secondPage =
        queryService.listInteractions(PRINCIPAL, null, firstPage.getNextCursor(), 2);
    assertEquals(1, secondPage.getItems().size());
    assertEquals(3, secondPage.getTotal());
    assertNull(secondPage.getNextCursor());

    // 环境上线：R1/R2 的待领取事实立即消失（无写事件），只剩另一环境的分组。
    markEnvironmentReady(firstEnvironmentId, UUID.randomUUID());
    assertFalse(
        threadService
            .getSnapshot(PRINCIPAL, second.threadId(), null)
            .getToolInvocations()
            .getFirst()
            .isWaitingForEnvironment());
    List<InteractionDTO> afterReady = drain(null, 10);
    assertEquals(1, afterReady.size());
    assertEnvironmentWait(
        afterReady.get(0), third.threadId(), secondEnvironmentId, 1, null, "CHAT_SPACE", null);
    // limit=1 必须跨过多个在线候选分组，而不是在过滤后丢失后面的离线分组。
    InteractionPageDTO filteredPage = queryService.listInteractions(PRINCIPAL, null, null, 1);
    assertEquals(1, filteredPage.getTotal());
    assertEquals(third.threadId().toString(), filteredPage.getItems().getFirst().rootThreadId());
    assertEquals(
        jdbc.queryForObject(
            "select lease_until from environment_connection where environment_id = ?",
            (rs, row) -> rs.getTimestamp(1).toInstant(),
            firstEnvironmentId),
        queryService.listInteractions(PRINCIPAL, null, null, 10).getFreshnessAt());
    assertTrue(
        runtime.listEnvironmentToolWaits(List.of(firstInvocationId)).getFirst().workAvailable());

    // CONNECTING 即使持有未到期租约也不算 READY，恢复 READY 后再次隐藏。
    jdbc.update(
        "update environment_connection set status = 'CONNECTING' where environment_id = ?",
        firstEnvironmentId);
    assertEquals(3, queryService.listInteractions(PRINCIPAL, null, null, 1).getTotal());
    jdbc.update(
        "update environment_connection set status = 'READY' where environment_id = ?",
        firstEnvironmentId);
    assertEquals(1, queryService.listInteractions(PRINCIPAL, null, null, 1).getTotal());

    // 模拟已过期的租约：不写任何等待行，分组按原始事实重新出现。
    markEnvironmentOffline(firstEnvironmentId);
    assertEquals(3, drain(null, 10).size());
  }

  /**
   * 环境等待只反映「待领取」事实：未到期的 Work、已签发执行租约的 Work、无环境亲和性的 server-side TOOL 都不进入投影；人工等待与环境等待按共享 {@code
   * (createdAt, id)} 归并，环境等待不冒充可操作 interaction。
   */
  @Test
  void environmentWaitExcludesNonWaitingFactsAndMergesWithManualInteractions() throws Exception {
    UUID environmentId = bindEnvironment("wa-env-due-" + UUID.randomUUID());
    UUID leasedEnvironmentId = bindEnvironment("wa-env-leased-" + UUID.randomUUID());

    // 到期待领取：唯一真正进入投影的环境等待分组。
    Seed due = seedStandaloneRoot(false, "{}", false, false, true, EnvironmentId.of(environmentId));
    bindChatSpace(due.sessionId());

    // 未到期：同一环境的 READY TOOL 调用已被安排到未来，不属于「现在可领取」。
    Seed future =
        seedStandaloneRoot(false, "{}", false, false, true, EnvironmentId.of(environmentId));
    bindChatSpace(future.sessionId());
    forceFutureAvailable(future.invocationId());

    // 已签发执行租约：节点在环境在线时领取了该 Work；随后环境离线，但有效执行租约仍阻止二次投递（也不呈现环境等待）。
    Seed leased =
        seedStandaloneRoot(false, "{}", false, false, true, EnvironmentId.of(leasedEnvironmentId));
    bindChatSpace(leased.sessionId());
    UUID ownerNodeId = UUID.randomUUID();
    markEnvironmentReady(leasedEnvironmentId, ownerNodeId);
    claimToolWork(leased.invocationId(), ownerNodeId);
    markEnvironmentOffline(leasedEnvironmentId);

    // server-side TOOL：没有冻结环境亲和性，不进入环境等待。
    Seed serverSide = seedStandaloneRoot(false, "{}", false, false, true);
    bindChatSpace(serverSide.sessionId());

    // 人工等待与环境等待共享同一键域：环境等待用组内最早调用坐标参与排序。
    Seed manual = seedStandaloneRoot(true, QUESTIONNAIRE, true, false, false);
    UUID manualWorkspaceId = bindChatSpace(manual.sessionId());

    List<InteractionDTO> items = drain(null, 1);

    assertEquals(
        2, items.size(), "future-due, leased and server-side facts must not enter the projection");
    InteractionDTO.EnvironmentWait environmentItem = environmentWait(items.get(0));
    assertEnvironmentWait(
        environmentItem,
        due.threadId(),
        environmentId,
        1,
        toolInvocation(due.invocationId()).createdAt(),
        "CHAT_SPACE",
        null);
    assertEquals(
        manual.invocationId().toString(),
        input(items.get(1)).toolInvocationId(),
        "the manual input keeps its operable tool invocation id");
    assertEquals("CHAT_SPACE", items.get(1).source().getKind());
    assertEquals(manualWorkspaceId.toString(), items.get(1).source().getId());

    // 真实 snapshot HTTP 不把聚合页的全局 freshnessAt 复制给每个调用。
    MockMvc mvc = MockMvcBuilders.webAppContextSetup(webContext).build();
    var futureTool = snapshotHttp(mvc, future.threadId()).path("toolInvocations").get(0);
    assertFalse(futureTool.path("waitingForEnvironment").asBoolean());
    assertEquals(
        jsonMapper
            .valueToTree(
                store
                    .transaction(
                        tx ->
                            tx.work()
                                .find(new WorkTarget(WorkTargetType.TOOL, future.invocationId())))
                    .orElseThrow()
                    .availableAt())
            .asDouble(),
        futureTool.path("environmentWaitFreshnessAt").asDouble());
    var leasedTool = snapshotHttp(mvc, leased.threadId()).path("toolInvocations").get(0);
    assertFalse(leasedTool.path("waitingForEnvironment").asBoolean());
    assertEquals(
        jsonMapper
            .valueToTree(
                store
                    .transaction(
                        tx ->
                            tx.work()
                                .find(new WorkTarget(WorkTargetType.TOOL, leased.invocationId())))
                    .orElseThrow()
                    .leaseUntil())
            .asDouble(),
        leasedTool.path("environmentWaitFreshnessAt").asDouble());
    var serverTool = snapshotHttp(mvc, serverSide.threadId()).path("toolInvocations").get(0);
    assertFalse(serverTool.path("waitingForEnvironment").asBoolean());
    assertTrue(serverTool.has("requiredEnvironmentName"));
    assertTrue(serverTool.path("requiredEnvironmentName").isNull());
    assertTrue(serverTool.has("environmentWaitFreshnessAt"));
    assertTrue(serverTool.path("environmentWaitFreshnessAt").isNull());
    var manualTool = snapshotHttp(mvc, manual.threadId()).path("toolInvocations").get(0);
    assertFalse(manualTool.path("waitingForEnvironment").asBoolean());
    assertTrue(manualTool.path("environmentWaitFreshnessAt").isNull());
  }

  /** 真实 PG + HTTP mapper：冻结路由不取当前 Thread，租约自然到期同 version GET 即变化、无持久写。 */
  @Test
  void toolSnapshotHttpUsesFrozenNameAndExpiresWithoutVersionChange() throws Exception {
    String name = "snapshot-frozen-" + UUID.randomUUID();
    UUID environmentId = bindEnvironment(name);
    Seed seed =
        seedStandaloneRoot(false, "{}", false, false, true, EnvironmentId.of(environmentId));
    bindChatSpace(seed.sessionId());
    // Work freezes its required environment independently from the branch execution settings.
    MockMvc mvc = MockMvcBuilders.webAppContextSetup(webContext).build();
    var offline = snapshotHttp(mvc, seed.threadId());
    var tool = offline.path("toolInvocations").get(0);
    assertEquals(environmentId.toString(), tool.path("requiredEnvironmentId").asText());
    assertEquals(name, tool.path("requiredEnvironmentName").asText());
    assertTrue(tool.path("waitingForEnvironment").asBoolean());
    assertTrue(tool.has("environmentWaitFreshnessAt"));
    assertTrue(tool.path("environmentWaitFreshnessAt").isNull());
    String version = offline.path("version").asText();
    UUID node = UUID.randomUUID();
    markEnvironmentReady(environmentId, node);
    jdbc.update(
        "update environment_connection set lease_until = statement_timestamp() + interval '2 seconds' where environment_id = ?",
        environmentId);
    Instant deadline =
        jdbc.queryForObject(
            "select lease_until from environment_connection where environment_id = ?",
            (rs, row) -> rs.getTimestamp(1).toInstant(),
            environmentId);
    WorkTarget target = new WorkTarget(WorkTargetType.TOOL, seed.invocationId());
    var before = store.transaction(tx -> tx.work().find(target)).orElseThrow();
    var online = snapshotHttp(mvc, seed.threadId());
    assertEquals(version, online.path("version").asText());
    var onlineTool = online.path("toolInvocations").get(0);
    assertFalse(onlineTool.path("waitingForEnvironment").asBoolean());
    assertEquals(0, queryService.listInteractions(PRINCIPAL, null, null, 1).getTotal());
    // 新字段与既有 Instant 用同一真实 HTTP mapper，epoch 时间戳而非独立字符串转换。
    assertTrue(onlineTool.path("environmentWaitFreshnessAt").isNumber());
    assertEquals(
        jsonMapper.valueToTree(deadline).asDouble(),
        onlineTool.path("environmentWaitFreshnessAt").asDouble());
    awaitTrue(
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "select lease_until <= statement_timestamp() from environment_connection where environment_id = ?",
                    Boolean.class,
                    environmentId)),
        "database environment lease must naturally expire");
    assertEquals(1, queryService.listInteractions(PRINCIPAL, null, null, 1).getTotal());
    var expired = snapshotHttp(mvc, seed.threadId());
    assertEquals(version, expired.path("version").asText());
    assertTrue(expired.path("toolInvocations").get(0).path("waitingForEnvironment").asBoolean());
    assertTrue(expired.path("toolInvocations").get(0).path("environmentWaitFreshnessAt").isNull());
    assertEquals(before, store.transaction(tx -> tx.work().find(target)).orElseThrow());
    assertEquals(ToolInvocationStatus.READY, toolInvocation(seed.invocationId()).status());
  }

  private JsonNode snapshotHttp(MockMvc mvc, UUID threadId) throws Exception {
    var response =
        mvc.perform(
                get("/api/harness/threads/" + threadId)
                    .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, PRINCIPAL))
            .andReturn()
            .getResponse();
    assertEquals(200, response.getStatus());
    return jsonMapper.readTree(response.getContentAsString());
  }

  /** 环境等待分组的公共断言：聚合身份、展示名、计数、排序代表、归属，且绝不冒充可操作 interaction。 */
  private void assertEnvironmentWait(
      InteractionDTO candidate,
      UUID expectedRootThreadId,
      UUID expectedEnvironmentId,
      int expectedWaitingCount,
      Instant expectedCreatedAt,
      String expectedSourceKind,
      String expectedWorkspaceId) {
    InteractionDTO.EnvironmentWait item = environmentWait(candidate);
    assertEquals(expectedEnvironmentId.toString(), item.environmentId());
    assertEquals(expectedWaitingCount, item.waitingCount());
    assertEquals(expectedRootThreadId.toString(), item.rootThreadId());
    assertEquals(expectedSourceKind, item.source().getKind());
    if (expectedWorkspaceId != null) {
      assertEquals(expectedWorkspaceId, item.source().getId());
    }
    if (expectedCreatedAt != null) {
      assertEquals(expectedCreatedAt, item.createdAt());
    }
    assertNotNull(item.environmentName());
  }

  // ------------------------------------------------------------------ fixture

  /** 在一个既有 Thread 上挂一个 READY TOOL 调用并冻结环境亲和性（环境等待投影的原始事实）。 */
  private UUID attachEnvironmentWait(UUID threadId, EnvironmentId environmentId) {
    return store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(threadId).orElseThrow();
          return attachWaiting(tx, thread, false, "{}", false, true, nextTime(), environmentId);
        });
  }

  /** 注册一个稳定 Environment 并返回其 id（环境等待投影按 id 从注册表补齐展示名）。 */
  private UUID bindEnvironment(String name) {
    UUID environmentId = UUID.randomUUID();
    jdbc.update(
        "insert into environment (id, owner_user_id, name, registration_token_hash, config) values (?, ?, ?,"
            + " encode(sha256(convert_to(?, 'UTF8')), 'hex'),"
            + " '{\"bashExecutable\":null,\"lsp\":null,\"proxyUrl\":null}'::jsonb)",
        environmentId,
        PRINCIPAL.userId(),
        name,
        "token-" + environmentId);
    return environmentId;
  }

  /** 让环境处于在线：READY 且租约未过期，承接节点为 {@code ownerNodeId}。 */
  private void markEnvironmentReady(UUID environmentId, UUID ownerNodeId) {
    jdbc.update(
        """
        insert into environment_connection (
            environment_id, cluster_node_id, lease_token, daemon_instance_id, route_generation,
            daemon_public_key, status, ready_metadata, last_seen_at, lease_until
        ) values (?, ?, ?, ?, ?, decode(repeat('00', 32), 'hex'), 'READY', '{}'::jsonb,
            statement_timestamp(), statement_timestamp() + interval '1 hour')
        on conflict (environment_id) do update
        set cluster_node_id = excluded.cluster_node_id,
            lease_token = excluded.lease_token,
            daemon_instance_id = excluded.daemon_instance_id,
            route_generation = excluded.route_generation,
            daemon_public_key = excluded.daemon_public_key,
            status = excluded.status,
            ready_metadata = excluded.ready_metadata,
            last_seen_at = excluded.last_seen_at,
            lease_until = excluded.lease_until
        """,
        environmentId,
        ownerNodeId,
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID());
  }

  /** 让环境的 READY 连接租约自然过期（只改租约，不产生任何等待行写事件）。 */
  private void markEnvironmentOffline(UUID environmentId) {
    jdbc.update(
        """
        update environment_connection
        set lease_until = statement_timestamp() - interval '1 second',
            last_seen_at = statement_timestamp() - interval '2 seconds'
        where environment_id = ?
        """,
        environmentId);
  }

  /** 把 TOOL Work 的 due 时间推进到未来，构造「尚未到期」事实。 */
  private void forceFutureAvailable(UUID invocationId) {
    jdbc.update(
        """
        update durable_work
        set available_at = statement_timestamp() + interval '1 hour'
        where target_kind = 'TOOL' and target_id = ?
        """,
        invocationId);
  }

  /** 由持有该环境 READY 连接租约的节点领取 TOOL Work，签发有效期远长于测试跨度的执行租约。 */
  private void claimToolWork(UUID invocationId, UUID ownerNodeId) {
    ClaimedWork claimed =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.TOOL,
                            UUID.randomUUID(),
                            Duration.ofMinutes(30),
                            ownerNodeId))
            .orElseThrow();
    assertEquals(invocationId, claimed.target().id());
  }

  /** 用真实 Runtime 接受 R -> {A,B} 且 A -> C 的可执行树；children 携带真实 join（parent/child 订阅关系）。 */
  private Tree buildTree() {
    UUID rootThreadId = acceptRoot("root work");
    UUID rootSessionId = threadState(rootThreadId).sessionId();
    UUID aThreadId = acceptChild(rootThreadId, "A work");
    UUID bThreadId = acceptChild(rootThreadId, "B work");
    UUID cThreadId = acceptChild(aThreadId, "C work");
    return new Tree(
        rootThreadId,
        rootSessionId,
        aThreadId,
        bThreadId,
        cThreadId,
        threadState(cThreadId).sessionId());
  }

  private UUID acceptRoot(String prompt) {
    UUID threadId = UUID.randomUUID();
    runtime.createSession(
        UUID.randomUUID(),
        threadId,
        prompt,
        SETTINGS,
        null,
        ignored -> {},
        AcceptancePreflight.IDENTITY);
    var agent = new TurnIdentity.AgentRef(SETTINGS.agentId(), PRINCIPAL.userId(), "builtin");
    runtime.submitTurn(
        new TurnCommand.Start(
            threadId,
            PRINCIPAL.userId(),
            UUID.randomUUID(),
            threadState(threadId).headEntryId(),
            agent.agentId(),
            null,
            AgentMessage.user(prompt),
            agent,
            null,
            new UUID(0L, 999L)),
        AcceptancePreflight.IDENTITY);
    return threadId;
  }

  private UUID acceptChild(UUID parentThreadId, String prompt) {
    UUID threadId = UUID.randomUUID();
    NewThreadCommand command = promptCommand(prompt);
    runtime.spawn(
        new SpawnRequest(
            threadId,
            UUID.randomUUID(),
            SETTINGS,
            List.of(command),
            parentThreadId,
            headEntryId(parentThreadId),
            null,
            false,
            ThreadConstraints.NONE,
            ThreadKind.SUBAGENT,
            JoinDelivery.NOTIFY_PARENT,
            new SpawnRequest.Budget(
                MAX_TURNS, MAX_DEPTH, MAX_CONCURRENT_CHILDREN, MAX_CONCURRENT_THREADS),
            UUID.randomUUID(),
            ThreadCommandPayloadJsonCodec.requestHash(
                new UserMessageCommandPayload(AgentMessage.user(prompt))),
            "Agent execution",
            null),
        AcceptancePreflight.IDENTITY);
    return threadId;
  }

  private static NewThreadCommand promptCommand(String prompt) {
    return new NewThreadCommand(
        new UserMessageCommandPayload(AgentMessage.user(prompt)),
        UUID.randomUUID(),
        ThreadCommandPayloadJsonCodec.requestHash(
            new UserMessageCommandPayload(AgentMessage.user(prompt))));
  }

  /** 为执行根 Session 建立真实 Workspace 归属和成员关系。 */
  private UUID bindChatSpace(UUID sessionId) {
    return bindChatSpace(PRINCIPAL, sessionId);
  }

  private UUID bindChatSpace(StudioPrincipal principal, UUID sessionId) {
    String title = "space-" + UUID.randomUUID();
    ChatSpaceService.Space space = chatSpaces.create(principal.userId(), title);
    UUID environmentId = bindEnvironment("space-env-" + UUID.randomUUID());
    jdbc.update(
        """
        insert into chat_space_item (
            space_id, session_id, position, environment_id, cwd, created_by_user_id
        ) values (?, ?, 0, ?, '/work', ?)
        """,
        space.id(),
        sessionId,
        environmentId,
        principal.userId());
    return space.id();
  }

  /**
   * 在既有 Thread 上按真实 Runtime 同款 domain 形状挂一个等待调用：ROOT -&gt; TURN_START -&gt; USER -&gt;
   * ASSISTANT(tool call) + SUCCEEDED Model + ToolInvocation；{@code freeze} 时再走 READY-&gt;WAITING
   * 转换。
   */
  private UUID attachWaiting(
      UUID threadId, boolean humanInput, String argumentsJson, boolean freeze) {
    TurnIdentity identity =
        freeze
            ? frozenTurnIdentity(threadId)
            : new TurnIdentity(
                UUID.randomUUID(),
                PRINCIPAL.userId(),
                new UUID(0L, 999L),
                new TurnIdentity.AgentRef(SETTINGS.agentId(), PRINCIPAL.userId(), "builtin"),
                null,
                List.of(),
                threadState(threadId).headEntryId(),
                0);
    return store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(threadId).orElseThrow();
          UUID invocationId =
              attachWaiting(
                  tx, thread, humanInput, argumentsJson, freeze, false, nextTime(), null, identity);
          if (identity != null) {
            turnIdentities.put(invocationId, identity);
          }
          return invocationId;
        });
  }

  /**
   * 独立执行根（无既有 join）：用于 ownerless 等待行与真实 ToolProcessor 的 YOLO 问卷场景。{@code requestToolWork} 时登记 TOOL
   * Work。
   */
  private Seed seedStandaloneRoot(
      boolean humanInput,
      String argumentsJson,
      boolean freeze,
      boolean yoloEnabled,
      boolean requestToolWork) {
    return seedStandaloneRoot(
        humanInput, argumentsJson, freeze, yoloEnabled, requestToolWork, null);
  }

  /** 同上，但可冻结 TOOL Work 的环境亲和性：用于构造「环境等待」原始事实。 */
  private Seed seedStandaloneRoot(
      boolean humanInput,
      String argumentsJson,
      boolean freeze,
      boolean yoloEnabled,
      boolean requestToolWork,
      EnvironmentId requiredEnvironmentId) {
    return seedStandaloneRoot(
        humanInput,
        argumentsJson,
        freeze,
        yoloEnabled,
        requestToolWork,
        requiredEnvironmentId,
        ThreadKind.USER);
  }

  private Seed seedStandaloneRoot(
      boolean humanInput,
      String argumentsJson,
      boolean freeze,
      boolean yoloEnabled,
      boolean requestToolWork,
      EnvironmentId requiredEnvironmentId,
      ThreadKind kind) {
    return store.transaction(
        tx -> {
          Instant now = nextTime();
          UUID sessionId = tx.nextId();
          tx.sessions().insert(new Session(sessionId, "session-" + sessionId, now));
          UUID rootEntryId = tx.nextId();
          tx.entries()
              .insert(new Entry(rootEntryId, sessionId, null, new RootPayload(SETTINGS), now));
          UUID threadId = tx.nextId();
          ThreadState thread =
              new ThreadState(
                  threadId,
                  sessionId,
                  null,
                  rootEntryId,
                  HASH,
                  "standalone",
                  threadId,
                  yoloEnabled ? PRINCIPAL.userId() : null,
                  kind,
                  ThreadConstraints.NONE,
                  ThreadExecutionControl.RUNNABLE,
                  0L,
                  1L,
                  0L,
                  now,
                  now);
          tx.threads().insert(thread);
          TurnIdentity identity =
              new TurnIdentity(
                  UUID.randomUUID(),
                  PRINCIPAL.userId(),
                  new UUID(0L, 999L),
                  new TurnIdentity.AgentRef(SETTINGS.agentId(), PRINCIPAL.userId(), "builtin"),
                  null,
                  List.of(),
                  rootEntryId,
                  0);
          UUID invocationId =
              attachWaiting(
                  tx,
                  thread,
                  humanInput,
                  argumentsJson,
                  freeze,
                  requestToolWork,
                  now,
                  requiredEnvironmentId,
                  identity);
          turnIdentities.put(invocationId, identity);
          return new Seed(threadId, sessionId, invocationId);
        });
  }

  private UUID attachWaiting(
      HarnessStore.Transaction tx,
      ThreadState thread,
      boolean humanInput,
      String argumentsJson,
      boolean freeze) {
    return attachWaiting(tx, thread, humanInput, argumentsJson, freeze, false, nextTime());
  }

  private UUID attachWaiting(
      HarnessStore.Transaction tx,
      ThreadState thread,
      boolean humanInput,
      String argumentsJson,
      boolean freeze,
      boolean requestToolWork,
      Instant now) {
    return attachWaiting(
        tx, thread, humanInput, argumentsJson, freeze, requestToolWork, now, null, null);
  }

  private UUID attachWaiting(
      HarnessStore.Transaction tx,
      ThreadState thread,
      boolean humanInput,
      String argumentsJson,
      boolean freeze,
      boolean requestToolWork,
      Instant now,
      EnvironmentId requiredEnvironmentId) {
    return attachWaiting(
        tx,
        thread,
        humanInput,
        argumentsJson,
        freeze,
        requestToolWork,
        now,
        requiredEnvironmentId,
        null);
  }

  private UUID attachWaiting(
      HarnessStore.Transaction tx,
      ThreadState thread,
      boolean humanInput,
      String argumentsJson,
      boolean freeze,
      boolean requestToolWork,
      Instant now,
      EnvironmentId requiredEnvironmentId,
      TurnIdentity identity) {
    UUID threadId = thread.id();
    UUID sessionId = thread.sessionId();
    UUID turnStartEntryId = tx.nextId();
    tx.entries()
        .insert(
            new Entry(
                turnStartEntryId,
                sessionId,
                thread.headEntryId(),
                new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, threadId, null, identity),
                now));
    ThreadState afterTurnStart = thread.advanceHead(turnStartEntryId, now);
    tx.threads().update(afterTurnStart);

    UUID userEntryId = tx.nextId();
    tx.entries().insert(new Entry(userEntryId, sessionId, turnStartEntryId, userMessage(), now));

    ToolBinding binding = humanInput ? askUserBinding() : shellBinding();
    String toolName = binding.descriptor().name();
    String callId = "call-" + toolName;
    ModelRequestSpec requestSpec = requestSpec(binding);
    ProviderResponse response = toolCallResponse(callId, toolName, argumentsJson);
    UUID modelId = tx.nextId();
    ModelInvocation model =
        new ModelInvocation(
            modelId,
            threadId,
            turnStartEntryId,
            turnStartEntryId,
            requestSpec,
            ModelInvocationStatus.READY,
            0,
            null,
            null,
            null,
            null,
            List.of(),
            now,
            now,
            null,
            null);
    ModelInvocation running = model.markRunning(now);
    // 结果 Entry 必须精确等于按执行事实重放的 assistant payload：实际型号与请求起始时间来自 RUNNING 调用。
    UUID assistantEntryId = tx.nextId();
    tx.entries()
        .insert(
            new Entry(
                assistantEntryId,
                sessionId,
                userEntryId,
                new BuiltinHistoryPayloadMapper()
                    .assistantPayload(
                        response,
                        requestSpec.toolBindings(),
                        running.actualSelection(),
                        running.requestedAt(),
                        running.actualEffort()),
                now));

    builtin(store, tx).insertModelInvocation(model);
    builtin(store, tx).updateModelInvocation(running);
    builtin(store, tx)
        .updateModelInvocation(running.succeed(response, running.streamCheckpoint(), now));
    builtin(store, tx)
        .updateModelInvocation(
            running
                .succeed(response, running.streamCheckpoint(), now)
                .attachResultEntry(assistantEntryId, now));

    UUID toolId = tx.nextId();
    ToolInvocation ready =
        new ToolInvocation(
            toolId,
            model.threadId(),
            model.turnStartEntryId(),
            assistantEntryId,
            0,
            new ToolCall(callId, toolName, argumentsJson),
            binding,
            ToolInvocationStatus.READY,
            0,
            null,
            null,
            null,
            now,
            now);
    tx.tools().insert(List.of(ready));
    if (freeze) {
      ToolInvocation waiting =
          humanInput
              ? ready.requestInput(now)
              : ready.requestApproval("tool approval requested", null, now);
      tx.tools().update(List.of(waiting));
    }
    tx.threads().update(afterTurnStart.advanceHead(assistantEntryId, now));
    if (requestToolWork) {
      tx.work().request(new WorkTarget(WorkTargetType.TOOL, toolId), requiredEnvironmentId);
    }
    return toolId;
  }

  private UUID turnId(UUID invocationId) {
    return turnIdentities.get(invocationId).turnId();
  }

  private TurnIdentity frozenTurnIdentity(UUID threadId) {
    UUID agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = ?",
            UUID.class,
            PRINCIPAL.userId(),
            AGENT);
    TransactionTemplate transactions = new TransactionTemplate(transactionManager);
    HarnessTurnAuthorization.Grant grant =
        transactions.execute(
            status ->
                turnAuthorization.lockStart(
                    PRINCIPAL.userId(), runtime.findRootThreadId(threadId).orElseThrow(), agentId));
    assertNotNull(grant);
    return new TurnIdentity(
        UUID.randomUUID(),
        PRINCIPAL.userId(),
        grant.spaceId(),
        new TurnIdentity.AgentRef(agentId, grant.agentOwnerId(), "builtin"),
        grant.placement(),
        List.of(),
        threadState(threadId).headEntryId(),
        0);
  }

  private static TurnToolApprovalCommand approvalCommand(
      UUID turnId,
      UUID threadId,
      UUID invocationId,
      ToolApprovalDecision decision,
      UUID decisionId,
      String actor,
      String reason) {
    return new TurnToolApprovalCommand(
        PRINCIPAL.userId(),
        turnId,
        new ToolApprovalCommand(threadId, invocationId, decision, decisionId, actor, reason));
  }

  private static TurnToolInputSubmissionCommand inputCommand(
      UUID actorId,
      UUID turnId,
      UUID threadId,
      UUID invocationId,
      UUID submissionId,
      String actor,
      boolean declined,
      List<List<String>> answers) {
    return new TurnToolInputSubmissionCommand(
        threadId, actorId, turnId, invocationId, submissionId, actor, declined, answers);
  }

  private static MessagePayload userMessage() {
    return new MessagePayload(
        new AgentMessage(
            AgentMessageRole.USER, List.of(new TextMessageContent("resolve the nested task"))),
        null,
        null);
  }

  private static ToolBinding askUserBinding() {
    InputSchema schema =
        new InputSchema(
            "ask user questionnaire",
            Map.of(
                "questions",
                new ArraySchema(
                    "questions",
                    new ObjectSchema(
                        "question",
                        Map.of("question", new StringSchema("question")),
                        Set.of("question"),
                        true))),
            Set.of("questions"),
            false);
    return new ToolBinding(
        new AgentToolDefinition(
            new ToolDescriptor(
                "ask_user",
                "ask the user a questionnaire",
                "ask_user",
                schema,
                ToolSideEffect.READ_ONLY,
                Duration.ofSeconds(30)),
            ToolVisibility.SELECTABLE),
        new ContributorBinding("builtin", "ask-user"),
        EnvironmentSupport.NONE,
        null,
        null,
        null);
  }

  private static ToolBinding shellBinding() {
    return new ToolBinding(
        new AgentToolDefinition(
            new ToolDescriptor(
                "shell",
                "run a shell command",
                "shell",
                new InputSchema("arguments", Map.of(), Set.of(), false),
                ToolSideEffect.READ_ONLY,
                Duration.ofSeconds(30)),
            ToolVisibility.SELECTABLE),
        new ContributorBinding("core", "shell"),
        EnvironmentSupport.NONE,
        null,
        null,
        null);
  }

  private static ModelRequestSpec requestSpec(ToolBinding binding) {
    return new ModelRequestSpec(
        ProviderType.OPENAI,
        modelDescriptor(),
        new ModelVariant("v1", null, PromptCacheRetention.NONE, null),
        1024,
        List.of(binding),
        List.of(),
        null,
        Map.of("system", "Test system instruction."),
        ImageInputTier.P1080);
  }

  private static ProviderResponse toolCallResponse(
      String callId, String toolName, String argumentsJson) {
    return new ProviderResponse(
        "",
        "",
        List.of(new ProviderToolCall(callId, toolName, argumentsJson)),
        GenerationStopReason.COMPLETE,
        new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L),
        null,
        null);
  }

  private static ModelDescriptor modelDescriptor() {
    return new ModelDescriptor(
        "provider", "model", "model", Set.of(ModelInputModality.TEXT), true, true, false, false);
  }

  // ------------------------------------------------------------------ reads / helpers

  private static InteractionDTO.Input input(InteractionDTO item) {
    return assertInstanceOf(InteractionDTO.Input.class, item);
  }

  /** 人工等待键：INPUT 与 APPROVAL 处在同一待处理分页流。 */
  private static String manualInvocationId(InteractionDTO item) {
    if (item instanceof InteractionDTO.Input input) {
      return input.toolInvocationId();
    }
    if (item instanceof InteractionDTO.Approval approval) {
      return approval.toolInvocationId();
    }
    throw new AssertionError("unexpected interaction: " + item);
  }

  private static InteractionDTO.Approval approval(InteractionDTO item) {
    return assertInstanceOf(InteractionDTO.Approval.class, item);
  }

  private static InteractionDTO.EnvironmentWait environmentWait(InteractionDTO item) {
    return assertInstanceOf(InteractionDTO.EnvironmentWait.class, item);
  }

  /** 分页拉取某个执行根的全部可见 waiting 行，直到源耗尽；游标按服务端返回原样回传。 */
  private List<InteractionDTO> drain(UUID rootThreadId, int limit) {
    List<InteractionDTO> all = new ArrayList<>();
    String cursor = null;
    for (int guard = 0; guard < 20; guard++) {
      InteractionPageDTO page =
          queryService.listInteractions(PRINCIPAL, rootThreadId, cursor, limit);
      all.addAll(page.getItems());
      if (page.getNextCursor() == null) {
        return all;
      }
      cursor = page.getNextCursor();
    }
    throw new AssertionError("interaction pagination did not terminate");
  }

  private ThreadState threadState(UUID threadId) {
    return store.transaction(tx -> tx.threads().find(threadId).orElseThrow());
  }

  private ToolInvocation toolInvocation(UUID invocationId) {
    return store.transaction(tx -> tx.tools().find(invocationId).orElseThrow());
  }

  private UUID headEntryId(UUID threadId) {
    return threadState(threadId).headEntryId();
  }

  /** C 的 join 直接派发者；缺失视为订阅关系破损。 */
  private UUID joinParentOf(UUID childThreadId) {
    return store.transaction(
        tx ->
            tx.joins().loadIncomplete(childThreadId).stream()
                .filter(join -> join.parentThreadId() != null)
                .map(join -> join.parentThreadId())
                .findFirst()
                .orElseThrow());
  }

  private boolean hasWork(WorkTargetType type, UUID targetId) {
    return store.transaction(tx -> tx.work().find(new WorkTarget(type, targetId)).isPresent());
  }

  /** 单调、毫秒精度且不回退的时间源：满足 Store 的毫秒与 notBefore 约束。 */
  private synchronized Instant nextTime() {
    Instant candidate = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    if (previousTime != null && !candidate.isAfter(previousTime)) {
      candidate = previousTime.plusMillis(1);
    }
    previousTime = candidate;
    return candidate;
  }

  private HarnessWorkDispatcher startTestDispatcher() {
    Duration lease = Duration.ofSeconds(30);
    HarnessWorkDispatcherConfig config =
        new HarnessWorkDispatcherConfig(lease, Duration.ofMillis(20), Duration.ofMillis(20), 64);
    ExecutorService drainExecutor =
        Executors.newSingleThreadExecutor(daemonThreads("interaction-test-drain-"));
    ExecutorService workerExecutor =
        new ThreadPoolExecutor(
            4,
            4,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(64),
            daemonThreads("interaction-test-worker-"),
            new ThreadPoolExecutor.AbortPolicy());
    ScheduledExecutorService pollScheduler =
        Executors.newSingleThreadScheduledExecutor(daemonThreads("interaction-test-poll-"));
    testExecutors.add(drainExecutor);
    testExecutors.add(workerExecutor);
    testExecutors.add(pollScheduler);
    HarnessWorkDispatcher dispatcher =
        new HarnessWorkDispatcher(
            UUID.randomUUID(),
            store,
            config,
            drainExecutor,
            workerExecutor,
            pollScheduler,
            Map.of(
                WorkTargetType.THREAD,
                threadProcessor::process,
                BuiltinWorkType.MODEL,
                modelProcessor::process,
                WorkTargetType.TOOL,
                toolProcessor::process));
    testDispatchers.add(dispatcher);
    dispatcher.start();
    return dispatcher;
  }

  private static ThreadFactory daemonThreads(String prefix) {
    AtomicInteger counter = new AtomicInteger();
    return runnable -> {
      Thread thread = new Thread(runnable, prefix + counter.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    };
  }

  private static void awaitTrue(BooleanSupplier condition, String message) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_SECONDS);
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      try {
        Thread.sleep(20);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted while waiting for: " + message, interrupted);
      }
    }
    throw new AssertionError("timed out waiting for: " + message);
  }

  private static final String QUESTIONNAIRE = loadQuestionnaire();

  private static String loadQuestionnaire() {
    ClassPathResource resource = new ClassPathResource("interaction/ask-user-questionnaire.json");
    try (InputStream input = resource.getInputStream()) {
      return new String(input.readAllBytes(), StandardCharsets.UTF_8).strip();
    } catch (IOException error) {
      throw new ExceptionInInitializerError(error);
    }
  }

  private record Tree(UUID root, UUID rootSessionId, UUID a, UUID b, UUID c, UUID cSessionId) {}

  private record Seed(UUID threadId, UUID sessionId, UUID invocationId) {}
}
