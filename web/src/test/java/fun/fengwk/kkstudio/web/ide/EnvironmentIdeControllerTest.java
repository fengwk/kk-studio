package fun.fengwk.kkstudio.web.ide;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.cluster.IdeClusterClient;
import fun.fengwk.kkstudio.ide.cluster.IdeOwnerRouter;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.daemon.IdeRequest;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeChangeDirectoryDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeCloseViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewBindingDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.ide.gateway.IdeBootstrapTicketService;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayOrigins;
import fun.fengwk.kkstudio.ide.http.EnvironmentIdeController;
import fun.fengwk.kkstudio.ide.view.IdeViewService;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.account.StudioSessionDigest;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.daemon.DaemonIdeLease;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeCommand;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeResult;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.SessionBlobAccess;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

/**
 * Environment IDE 视图控制 API 的实际 HTTP 契约：成功路径映射与参数转发，以及 domain 错误（dirty 拒绝 400、IDE 通道不可用
 * 409）与请求体错误的统一 problem+json。目录枚举不再是 Studio API：目录选择只发生在 VS Code 工作台内。
 */
class EnvironmentIdeControllerTest {

  private static final UUID ENV_ID = UUID.fromString("55555555-5555-4555-8555-555555555555");
  private static final UUID CHAT_SPACE_ID = UUID.fromString("88888888-8888-4888-8888-888888888888");
  private static final String VIEW_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
  private static final String DOCUMENT_ID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
  private static final String EVENT_NODE_ID = "11111111-1111-4111-8111-111111111111";
  private static final String CONNECTION_ID = "22222222-2222-4222-8222-222222222222";
  private static final String CLAIM_ID = "33333333-3333-4333-8333-333333333333";
  private static final String DIRTY_REJECTION =
      "save or discard unsaved changes before switching directory";
  private static final String STUDIO_ORIGIN = "http://localhost";
  private static final String IDE_ORIGIN = "http://localhost:8081";
  private static final String STUDIO_SESSION_TOKEN = "fixture-studio-session";
  private static final StudioSessionDigest STUDIO_SESSION_DIGEST =
      new StudioSessionDigest("55c511f19413b58cb21e0304f468ea644a7edd003698b3e51ddf85e44888d2a0");
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(UUID.randomUUID(), "ide-test", StudioRole.USER);
  private static final ObjectMapper OBJECT_MAPPER = StrictHttpJsonMapperTestSupport.strictHttp();

  private IdeOwnerRouter ideOwnerRouter;
  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    ideOwnerRouter = mock(IdeOwnerRouter.class);
    EnvironmentIdeController controller =
        new EnvironmentIdeController(ideOwnerRouter, new IdeGatewayOrigins(IDE_ORIGIN));
    mockMvc =
        MockMvcBuilders.standaloneSetup(controller)
            .defaultRequest(
                post("/")
                    .requestAttr("studioPrincipal", PRINCIPAL)
                    .header("Origin", STUDIO_ORIGIN)
                    .cookie(new Cookie(StudioBrowserSession.COOKIE, STUDIO_SESSION_TOKEN)))
            .setControllerAdvice(new ProblemAdvice(new MessageService()))
            .setMessageConverters(StrictHttpJsonMapperTestSupport.httpMessageConverter())
            .build();
  }

  /** 已删除的目录枚举端点不再存在；绑定命令仍映射到对应服务。 */
  @Test
  void removedDirectoryListingEndpointIsGoneAndMobileLayoutRoutes() throws Exception {
    mockMvc
        .perform(get("/api/ide/environments/" + ENV_ID + "/directories").param("path", "/a b"))
        .andExpect(status().isNotFound());
    mockMvc
        .perform(
            post("/api/ide/environments/" + ENV_ID + "/views/" + VIEW_ID + "/apply-mobile-layout")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"browserSessionId\":\""
                        + DOCUMENT_ID
                        + "\",\"expectedDaemonInstanceId\":\"daemon-instance\",\"bindingEpoch\":\"7\"}"))
        .andExpect(status().isNoContent());
    ArgumentCaptor<EnvironmentIdeViewBindingDTO> body =
        ArgumentCaptor.forClass(EnvironmentIdeViewBindingDTO.class);
    verify(ideOwnerRouter)
        .collapseMobile(eq(EnvironmentId.of(ENV_ID)), eq(VIEW_ID), body.capture(), eq(PRINCIPAL));
    assertEquals(DOCUMENT_ID, body.getValue().getBrowserSessionId());
    assertEquals(7L, body.getValue().getBindingEpoch());
  }

  /** 单视图 GET 已移除；仅支持 PUT 的视图资源必须拒绝 GET，且不得调用 owner router。 */
  @Test
  void removedSingleViewGetEndpointIsMethodNotAllowed() throws Exception {
    mockMvc
        .perform(get("/api/ide/environments/" + ENV_ID + "/views/" + VIEW_ID))
        .andExpect(status().isMethodNotAllowed());

    verifyNoInteractions(ideOwnerRouter);
  }

  /** 意图：OPEN_VIEW 返回 200 与受控 entryUrl，并把路径中的 environmentId 与请求体原样转发给服务。 */
  @Test
  void openViewForwardsRequestAndReturnsEntryUrl() throws Exception {
    EnvironmentIdeViewDTO view = view("/workspace");
    view.setEntryUrl(IDE_ORIGIN + "/ide/bootstrap?ticket=t");
    view.setEntryExpiresAt(Instant.parse("2025-01-01T00:00:00Z"));
    view.setRequiresResume(false);
    when(ideOwnerRouter.openView(
            eq(EnvironmentId.of(ENV_ID)),
            eq(VIEW_ID),
            any(),
            eq(PRINCIPAL),
            eq(STUDIO_SESSION_DIGEST),
            eq(STUDIO_ORIGIN),
            eq(IDE_ORIGIN)))
        .thenReturn(view);

    mockMvc
        .perform(
            put("/api/ide/environments/" + ENV_ID + "/views/" + VIEW_ID)
                .locale(Locale.US)
                .contentType(MediaType.APPLICATION_JSON)
                .content(openViewBody("/workspace", CHAT_SPACE_ID.toString())))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.viewId").value(VIEW_ID))
        .andExpect(jsonPath("$.environmentId").value(ENV_ID.toString()))
        .andExpect(jsonPath("$.directory").value("/workspace"))
        .andExpect(jsonPath("$.entryUrl").value(IDE_ORIGIN + "/ide/bootstrap?ticket=t"))
        .andExpect(jsonPath("$.requiresResume").value(false))
        .andExpect(jsonPath("$.entryExpiresAt").exists());

    ArgumentCaptor<EnvironmentIdeOpenViewDTO> request =
        ArgumentCaptor.forClass(EnvironmentIdeOpenViewDTO.class);
    verify(ideOwnerRouter)
        .openView(
            eq(EnvironmentId.of(ENV_ID)),
            eq(VIEW_ID),
            request.capture(),
            eq(PRINCIPAL),
            eq(STUDIO_SESSION_DIGEST),
            eq(STUDIO_ORIGIN),
            eq(IDE_ORIGIN));
    assertTrue(request.getValue() instanceof EnvironmentIdeOpenViewDTO.Create);
    EnvironmentIdeOpenViewDTO.Create create = (EnvironmentIdeOpenViewDTO.Create) request.getValue();
    assertEquals(DOCUMENT_ID, create.browserSessionId());
    assertEquals(EVENT_NODE_ID, create.eventNodeId());
    assertEquals(CONNECTION_ID, create.connectionId());
    assertEquals(CLAIM_ID, create.claimId());
    assertEquals("1", create.intentRevision());
    assertEquals("/workspace", create.directory());
    assertEquals(CHAT_SPACE_ID.toString(), create.chatSpaceId());
  }

  /** 零根视图在 HTTP 契约上缺省 directory，但仍带权威 workspacePath。 */
  @Test
  void openViewReturnsNullDirectoryForAZeroRootWorkspace() throws Exception {
    EnvironmentIdeViewDTO view = view(null);
    view.setWorkspacePath("/managed/zero.code-workspace");
    view.setRequiresResume(false);
    when(ideOwnerRouter.openView(
            eq(EnvironmentId.of(ENV_ID)),
            eq(VIEW_ID),
            any(),
            eq(PRINCIPAL),
            eq(STUDIO_SESSION_DIGEST),
            eq(STUDIO_ORIGIN),
            eq(IDE_ORIGIN)))
        .thenReturn(view);

    mockMvc
        .perform(
            put("/api/ide/environments/" + ENV_ID + "/views/" + VIEW_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content(openViewBody(null)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.directory").doesNotExist())
        .andExpect(jsonPath("$.workspacePath").value("/managed/zero.code-workspace"));

    ArgumentCaptor<EnvironmentIdeOpenViewDTO> request =
        ArgumentCaptor.forClass(EnvironmentIdeOpenViewDTO.class);
    verify(ideOwnerRouter)
        .openView(
            eq(EnvironmentId.of(ENV_ID)),
            eq(VIEW_ID),
            request.capture(),
            eq(PRINCIPAL),
            eq(STUDIO_SESSION_DIGEST),
            eq(STUDIO_ORIGIN),
            eq(IDE_ORIGIN));
    assertTrue(request.getValue() instanceof EnvironmentIdeOpenViewDTO.Create);
    assertNull(
        ((EnvironmentIdeOpenViewDTO.Create) request.getValue()).directory(),
        "the wire contract keeps directory optional");
  }

  /**
   * 真实浏览器验收的回归点：Daemon 拒绝 dirty 文档换目录必须保持 HTTP 400 与 {@code validation} code，且 Daemon 文案进入 {@code
   * detail}（浏览器据此确认拒绝原因就是未保存改动，而不是其它校验失败）。
   */
  @Test
  void changeDirectoryKeepsDirtyRejectionAsBadRequestValidation() throws Exception {
    when(ideOwnerRouter.changeDirectory(
            eq(EnvironmentId.of(ENV_ID)), eq(VIEW_ID), any(), eq(PRINCIPAL)))
        .thenThrow(DomainException.validation("environment", DIRTY_REJECTION));

    mockMvc
        .perform(
            put("/api/ide/environments/" + ENV_ID + "/views/" + VIEW_ID + "/directory")
                .locale(Locale.US)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"browserSessionId\":\""
                        + DOCUMENT_ID
                        + "\",\"expectedDaemonInstanceId\":\"daemon-instance\",\"bindingEpoch\":\"7\",\"directory\":\"/workspace/subdir\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.status").value(400))
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.detail").value(DIRTY_REJECTION))
        .andExpect(jsonPath("$.title").value("Invalid environment request."));
  }

  /** 意图：CHANGE_DIRECTORY 成功时返回 200 与更新后的目录，不伪造新的 bootstrap 入口。 */
  @Test
  void changeDirectoryReturnsUpdatedDirectoryAndForwardsDocumentEpoch() throws Exception {
    when(ideOwnerRouter.changeDirectory(
            eq(EnvironmentId.of(ENV_ID)), eq(VIEW_ID), any(), eq(PRINCIPAL)))
        .thenReturn(view("/workspace/subdir"));

    mockMvc
        .perform(
            put("/api/ide/environments/" + ENV_ID + "/views/" + VIEW_ID + "/directory")
                .locale(Locale.US)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"browserSessionId\":\""
                        + DOCUMENT_ID
                        + "\",\"expectedDaemonInstanceId\":\"daemon-instance\",\"bindingEpoch\":\"7\",\"directory\":\"/workspace/subdir\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.viewId").value(VIEW_ID))
        .andExpect(jsonPath("$.directory").value("/workspace/subdir"))
        .andExpect(jsonPath("$.entryUrl").doesNotExist());

    ArgumentCaptor<EnvironmentIdeChangeDirectoryDTO> request =
        ArgumentCaptor.forClass(EnvironmentIdeChangeDirectoryDTO.class);
    verify(ideOwnerRouter)
        .changeDirectory(
            eq(EnvironmentId.of(ENV_ID)), eq(VIEW_ID), request.capture(), eq(PRINCIPAL));
    assertEquals(DOCUMENT_ID, request.getValue().getBrowserSessionId());
    assertEquals(7L, request.getValue().getBindingEpoch());
    assertEquals("/workspace/subdir", request.getValue().getDirectory());
  }

  /** 意图：离线/排队/超时等 IDE 通道故障统一映射为 409 unavailable，机器码不随 locale 变化，用户可见 message 按请求 locale 本地化。 */
  @ParameterizedTest
  @CsvSource({
    "en-US,The environment IDE is unavailable. Try again later.",
    "zh-CN,环境 IDE 当前不可用，请稍后重试。"
  })
  void ideChannelFailuresReturnTypedConflictInRequestLocale(
      String languageTag, String expectedMessage) throws Exception {
    when(ideOwnerRouter.changeDirectory(
            eq(EnvironmentId.of(ENV_ID)), eq(VIEW_ID), any(), eq(PRINCIPAL)))
        .thenThrow(
            DomainException.unavailable("IDE_UNAVAILABLE", "environment IDE command timed out"));

    mockMvc
        .perform(
            put("/api/ide/environments/" + ENV_ID + "/views/" + VIEW_ID + "/directory")
                .locale(Locale.forLanguageTag(languageTag))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"browserSessionId\":\""
                        + DOCUMENT_ID
                        + "\",\"expectedDaemonInstanceId\":\"daemon-instance\",\"bindingEpoch\":\"7\",\"directory\":\"/workspace/subdir\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.status").value(409))
        .andExpect(jsonPath("$.code").value("unavailable"))
        .andExpect(jsonPath("$.reason").value("IDE_UNAVAILABLE"))
        .andExpect(jsonPath("$.detail").value("environment IDE command timed out"))
        .andExpect(jsonPath("$.title").value(expectedMessage));
  }

  /** 意图：非法 environmentId 在进入服务之前即被拒绝为 400，且错误 resource 指向该参数。 */
  @Test
  void invalidEnvironmentIdIsRejectedWithoutTouchingService() throws Exception {
    mockMvc
        .perform(
            put("/api/ide/environments/not-a-uuid/views/" + VIEW_ID)
                .locale(Locale.US)
                .contentType(MediaType.APPLICATION_JSON)
                .content(openViewBody("/workspace")))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.detail").value(containsString("environmentId")));

    verifyNoInteractions(ideOwnerRouter);
  }

  /** 意图：无法反序列化的请求体仍走统一 400 problem，不泄露 parser 细节也不触达服务。 */
  @Test
  void malformedJsonBodyUsesCanonicalBadRequestEnvelope() throws Exception {
    mockMvc
        .perform(
            put("/api/ide/environments/" + ENV_ID + "/views/" + VIEW_ID + "/directory")
                .locale(Locale.US)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{ invalid json"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.type").value("about:blank"))
        .andExpect(jsonPath("$.title").value("The request is invalid."))
        .andExpect(jsonPath("$.detail").value("Failed to read request"));

    verifyNoInteractions(ideOwnerRouter);
  }

  /** 意图：终端/关闭 204 且请求体中的 document 与 epoch 原样转发，旧代际不能作用到新绑定。 */
  @Test
  void focusTerminalAndCloseViewReturnNoContent() throws Exception {
    mockMvc
        .perform(
            post("/api/ide/environments/" + ENV_ID + "/views/" + VIEW_ID + "/focus-terminal")
                .locale(Locale.US)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"browserSessionId\":\""
                        + DOCUMENT_ID
                        + "\",\"expectedDaemonInstanceId\":\"daemon-instance\",\"bindingEpoch\":\"7\"}"))
        .andExpect(status().isNoContent());
    mockMvc
        .perform(
            post("/api/ide/environments/" + ENV_ID + "/views/" + VIEW_ID + "/close")
                .locale(Locale.US)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"browserSessionId\":\""
                        + DOCUMENT_ID
                        + "\",\"expectedDaemonInstanceId\":\"daemon-instance\",\"bindingEpoch\":\"7\",\"discard\":false}"))
        .andExpect(status().isNoContent());

    ArgumentCaptor<EnvironmentIdeViewBindingDTO> focus =
        ArgumentCaptor.forClass(EnvironmentIdeViewBindingDTO.class);
    ArgumentCaptor<EnvironmentIdeCloseViewDTO> close =
        ArgumentCaptor.forClass(EnvironmentIdeCloseViewDTO.class);
    verify(ideOwnerRouter)
        .focusTerminal(eq(EnvironmentId.of(ENV_ID)), eq(VIEW_ID), focus.capture(), eq(PRINCIPAL));
    verify(ideOwnerRouter)
        .closeView(eq(EnvironmentId.of(ENV_ID)), eq(VIEW_ID), close.capture(), eq(PRINCIPAL));
    assertEquals(DOCUMENT_ID, focus.getValue().getBrowserSessionId());
    assertEquals(7L, focus.getValue().getBindingEpoch());
    assertEquals(DOCUMENT_ID, close.getValue().getBrowserSessionId());
    assertEquals(7L, close.getValue().getBindingEpoch());
    assertFalse(close.getValue().isDiscard());
  }

  /** 关闭必须显式给出 discard；缺失在 HTTP 边界即为 validation，不落到默认 false。 */
  @Test
  void closeRequiresExplicitDiscard() throws Exception {
    mockMvc
        .perform(
            post("/api/ide/environments/" + ENV_ID + "/views/" + VIEW_ID + "/close")
                .locale(Locale.US)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"browserSessionId\":\""
                        + DOCUMENT_ID
                        + "\",\"expectedDaemonInstanceId\":\"daemon-instance\",\"bindingEpoch\":\"7\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.detail").value("discard is required"));

    verifyNoInteractions(ideOwnerRouter);
  }

  /** 意图：未知字段必须被严格拒绝，避免 IDE 契约静默漂移。 */
  @Test
  void rejectsUnknownRequestFields() throws Exception {
    mockMvc
        .perform(
            put("/api/ide/environments/" + ENV_ID + "/views/" + VIEW_ID + "/directory")
                .locale(Locale.US)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"browserSessionId\":\""
                        + DOCUMENT_ID
                        + "\",\"expectedDaemonInstanceId\":\"daemon-instance\",\"bindingEpoch\":\"7\",\"directory\":\"/workspace\",\"unknown\":true}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.detail").value("unknown is not allowed"));

    verifyNoInteractions(ideOwnerRouter);
  }

  private static ChatSpaceAccess allowedChatSpaceAccess() {
    ChatSpaceAccess access = mock(ChatSpaceAccess.class);
    when(access.canUseEnv(PRINCIPAL.userId(), ENV_ID, null)).thenReturn(true);
    return access;
  }

  /**
   * 意图：坏目录（空白/超长/控制字符）在真实服务链路与统一 Advice 组合下必须是 400 {@code validation}，而不是穿透为 500；OPEN_VIEW 与
   * CHANGE_DIRECTORY 共用同一 wire 事实源，且失败不产生任何 Daemon 命令（无 Native 视图副作用）。
   */
  @ParameterizedTest
  @MethodSource("invalidDirectories")
  void invalidDirectoryIsRejectedAsBadRequestWithoutDaemonCommand(String directory)
      throws Exception {
    RecordingIdeTransport transport = new RecordingIdeTransport();
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.route(EnvironmentId.of(ENV_ID)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    IdeClusterClient remoteClient = mock(IdeClusterClient.class);
    MockMvc realChain = realChain(transport, registry, remoteClient, IDE_ORIGIN);

    String openRequest = openViewBody(directory);
    realChain
        .perform(
            put("/api/ide/environments/" + ENV_ID + "/views/" + VIEW_ID)
                .locale(Locale.US)
                .contentType(MediaType.APPLICATION_JSON)
                .content(openRequest))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.detail", containsString("directory")));

    EnvironmentIdeChangeDirectoryDTO changeRequest = new EnvironmentIdeChangeDirectoryDTO();
    changeRequest.setBrowserSessionId(DOCUMENT_ID);
    changeRequest.setBindingEpoch(7L);
    changeRequest.setExpectedDaemonInstanceId("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    changeRequest.setDirectory(directory);
    realChain
        .perform(
            put("/api/ide/environments/" + ENV_ID + "/views/" + VIEW_ID + "/directory")
                .locale(Locale.US)
                .contentType(MediaType.APPLICATION_JSON)
                .content(OBJECT_MAPPER.writeValueAsString(changeRequest)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.detail", containsString("directory")));

    assertNull(transport.command);
    verifyNoInteractions(remoteClient);
  }

  @Test
  void unusableIdeOriginFailsBeforeRoutingOrSendingDaemonCommands() throws Exception {
    RecordingIdeTransport transport = new RecordingIdeTransport();
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    IdeClusterClient remoteClient = mock(IdeClusterClient.class);
    realChain(transport, registry, remoteClient, STUDIO_ORIGIN)
        .perform(
            put("/api/ide/environments/" + ENV_ID + "/views/" + VIEW_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content(openViewBody("/workspace")))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("unavailable"))
        .andExpect(jsonPath("$.reason").value("IDE_ORIGIN_UNAVAILABLE"));
    verifyNoInteractions(registry, remoteClient);
    assertNull(transport.command);
  }

  private static MockMvc realChain(
      RecordingIdeTransport transport,
      ClusterNodeRegistry registry,
      IdeClusterClient remoteClient,
      String ideOrigin) {
    IdeViewService viewService =
        new IdeViewService(
            transport,
            new IdeBootstrapTicketService(),
            mock(IdeBrowserUseAccess.class),
            new IdeViewSnapshotStore(environmentId -> Optional.empty()),
            Duration.ofSeconds(5),
            allowedChatSpaceAccess(),
            mock(SessionBlobAccess.class),
            mock(StorageBlobContentService.class));
    IdeOwnerRouter service = new IdeOwnerRouter(registry, remoteClient, viewService);
    return MockMvcBuilders.standaloneSetup(
            new EnvironmentIdeController(service, new IdeGatewayOrigins(ideOrigin)))
        .defaultRequest(
            post("/")
                .requestAttr("studioPrincipal", PRINCIPAL)
                .header("Origin", STUDIO_ORIGIN)
                .cookie(new Cookie(StudioBrowserSession.COOKIE, STUDIO_SESSION_TOKEN)))
        .setControllerAdvice(new ProblemAdvice(new MessageService()))
        .build();
  }

  /** Recovery may fence by daemon instance without an epoch; absence differs from explicit null. */
  @Test
  void acceptsInstanceOnlyRecoveryFenceOverHttp() throws Exception {
    EnvironmentIdeViewDTO view = view("/workspace");
    when(ideOwnerRouter.openView(
            eq(EnvironmentId.of(ENV_ID)),
            eq(VIEW_ID),
            any(),
            eq(PRINCIPAL),
            eq(STUDIO_SESSION_DIGEST),
            eq(STUDIO_ORIGIN),
            eq(IDE_ORIGIN)))
        .thenReturn(view);

    mockMvc
        .perform(
            put("/api/ide/environments/" + ENV_ID + "/views/" + VIEW_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    openRecoverBody(
                        ",\"expectedDaemonInstanceId\":\"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa\"")))
        .andExpect(status().isOk());

    ArgumentCaptor<EnvironmentIdeOpenViewDTO> request =
        ArgumentCaptor.forClass(EnvironmentIdeOpenViewDTO.class);
    verify(ideOwnerRouter)
        .openView(
            eq(EnvironmentId.of(ENV_ID)),
            eq(VIEW_ID),
            request.capture(),
            eq(PRINCIPAL),
            eq(STUDIO_SESSION_DIGEST),
            eq(STUDIO_ORIGIN),
            eq(IDE_ORIGIN));
    assertTrue(request.getValue() instanceof EnvironmentIdeOpenViewDTO.Recover);
    EnvironmentIdeOpenViewDTO.Recover recover =
        (EnvironmentIdeOpenViewDTO.Recover) request.getValue();
    assertEquals("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", recover.expectedDaemonInstanceId());
    assertNull(recover.expectedBindingEpoch());
  }

  /**
   * Open action is a strict tagged union; numbers and mixed/partial action fields fail at HTTP
   * parsing.
   */
  @ParameterizedTest
  @MethodSource("invalidOpenBodies")
  void rejectsInvalidOpenActionShapesBeforeCallingRouter(String body) throws Exception {
    mockMvc
        .perform(
            put("/api/ide/environments/" + ENV_ID + "/views/" + VIEW_ID)
                .locale(Locale.US)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"));

    verifyNoInteractions(ideOwnerRouter);
  }

  private static Stream<String> invalidOpenBodies() {
    String common =
        "\"browserSessionId\":\""
            + DOCUMENT_ID
            + "\",\"eventNodeId\":\""
            + EVENT_NODE_ID
            + "\",\"connectionId\":\""
            + CONNECTION_ID
            + "\",\"claimId\":\""
            + CLAIM_ID
            + "\",\"intentRevision\":\"1\"";
    String recover =
        "{\"action\":\"recover\","
            + common
            + ",\"originalClaimId\":\"44444444-4444-4444-8444-444444444444\",\"originalEventNodeId\":\"55555555-5555-4555-8555-555555555555\",\"originalConnectionId\":\"66666666-6666-4666-8666-666666666666\"";
    return Stream.of(
        "{\"action\":\"unknown\"," + common + "}",
        "{\"action\":\"create\","
            + common.replace("\"intentRevision\":\"1\"", "\"intentRevision\":1")
            + "}",
        "{\"action\":\"resume\","
            + common
            + ",\"expectedDaemonInstanceId\":\"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa\",\"expectedBindingEpoch\":7}",
        "{\"action\":\"create\","
            + common
            + ",\"directory\":\"/workspace\",\"expectedDaemonInstanceId\":\"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa\",\"expectedBindingEpoch\":\"7\"}",
        recover + ",\"expectedBindingEpoch\":\"7\"}",
        recover + ",\"expectedDaemonInstanceId\":null}",
        recover + ",\"expectedBindingEpoch\":null}",
        recover
            + ",\"expectedDaemonInstanceId\":\"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa\",\"expectedBindingEpoch\":null}",
        recover + ",\"expectedDaemonInstanceId\":null,\"expectedBindingEpoch\":\"7\"}",
        recover + ",\"expectedDaemonInstanceId\":null,\"expectedBindingEpoch\":null}");
  }

  private static Stream<String> invalidDirectories() {
    return Stream.of("   ", "a".repeat(4097), "/tmp/\u0001");
  }

  private static EnvironmentIdeViewDTO view(String directory) {
    EnvironmentIdeViewDTO view = new EnvironmentIdeViewDTO();
    view.setViewId(VIEW_ID);
    view.setEnvironmentId(ENV_ID.toString());
    view.setDirectory(directory);
    return view;
  }

  private static String openRecoverBody(String recoveryFence) {
    return "{\"action\":\"recover\",\"browserSessionId\":\""
        + DOCUMENT_ID
        + "\",\"eventNodeId\":\""
        + EVENT_NODE_ID
        + "\",\"connectionId\":\""
        + CONNECTION_ID
        + "\",\"claimId\":\""
        + CLAIM_ID
        + "\",\"intentRevision\":\"1\",\"originalClaimId\":\"44444444-4444-4444-8444-444444444444\",\"originalEventNodeId\":\"55555555-5555-4555-8555-555555555555\",\"originalConnectionId\":\"66666666-6666-4666-8666-666666666666\""
        + recoveryFence
        + "}";
  }

  private static String openViewBody(String directory) throws Exception {
    return openViewBody(directory, null);
  }

  private static String openViewBody(String directory, String chatSpaceId) throws Exception {
    return OBJECT_MAPPER.writeValueAsString(
        new EnvironmentIdeOpenViewDTO.Create(
            DOCUMENT_ID, EVENT_NODE_ID, CONNECTION_ID, CLAIM_ID, "1", directory, chatSpaceId));
  }

  /** 记录发出的 IDE 命令的传输替身：真实服务链路只需证明坏目录未产生任何命令。 */
  private static final class RecordingIdeTransport extends IdeCommandTransport {

    private RecordingIdeTransport() {
      super(mock(EnvironmentDaemonServer.class));
    }

    private static final String DAEMON_INSTANCE = "33333333-3333-3333-3333-333333333333";
    private static final UUID LEASE = new UUID(0L, 77L);

    IdeCommand command;

    @Override
    public IdeRequest requestIde(EnvironmentId environmentId, IdeCommand ideCommand) {
      command = ideCommand;
      CompletableFuture<IdeResult> reply = new CompletableFuture<>();
      reply.complete(
          IdeResult.newBuilder()
              .setOk(false)
              .setCode("UNAVAILABLE")
              .setMessage("not used by this test")
              .build());
      return new IdeRequest(
          new DaemonConnectionIdentity(environmentId, DAEMON_INSTANCE), UUID.randomUUID(), reply);
    }

    @Override
    public void abandonIde(UUID id) {
      // 这里的替身不需要收敛语义：合法命令会立即成功回执。
    }

    @Override
    public Optional<DaemonConnectionIdentity> connectionIdentity(EnvironmentId environmentId) {
      return Optional.empty();
    }

    @Override
    public void sendIdeLease(
        EnvironmentId environmentId,
        DaemonConnectionIdentity expectedIdentity,
        DaemonIdeLease lease) {
      // 这里的替身只验证坏目录不进入传输，不需要租约发送。
    }
  }
}
