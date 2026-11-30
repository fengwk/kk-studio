package fun.fengwk.kkstudio.web.controller;

import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.harness.http.HarnessCommandBatchService;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadCommandBatchController;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.ResourceAccess;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 既有 Thread 的唯一通用命令写入口 HTTP 契约：path 定位 Thread、请求体只携带精确 cursor 与有序命令，不携带 owner/target；202 只表示
 * durable acceptance 已提交，响应回读接受后的权威 Thread snapshot。
 */
class HarnessThreadCommandBatchControllerTest {

  /** 请求 path 的 Thread（客户端预分配身份）。 */
  private static final String THREAD_ID = "00000000-0000-0000-0000-000000000012";

  /** 精确 CAS cursor 的 head Entry。 */
  private static final String HEAD_ENTRY_ID = "00000000-0000-0000-0000-000000000013";

  private static final String COMMAND_KEY = "00000000-0000-0000-0000-000000000014";
  private static final String SET_COMMAND_KEY = "00000000-0000-0000-0000-000000000015";
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(
          UUID.fromString("00000000-0000-0000-0000-000000000020"), "tester", StudioRole.USER);

  /** fixture 的权威 Thread id：接受后回读的 snapshot，与 path 的客户端 threadId 是不同事实。 */
  private static final String AUTHORITATIVE_THREAD_ID = "00000000-0000-0000-0000-000000000001";

  private HarnessCommandAcceptanceOrchestrator acceptanceService;
  private HarnessRuntime runtime;
  private ResourceAccess resourceAccess;
  private PlatformTransactionManager transactions;
  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    acceptanceService = mock(HarnessCommandAcceptanceOrchestrator.class);
    runtime = mock(HarnessRuntime.class);
    resourceAccess = mock(ResourceAccess.class);
    transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    HarnessThreadCommandBatchController controller =
        new HarnessThreadCommandBatchController(
            new HarnessCommandBatchService(
                acceptanceService, runtime, resourceAccess, transactions));
    mockMvc =
        MockMvcBuilders.standaloneSetup(controller)
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .defaultRequest(
                get("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, PRINCIPAL))
            .setMessageConverters(
                new JacksonJsonHttpMessageConverter(StrictHttpJsonMapperTestSupport.strictHttp()))
            .setControllerAdvice(new ProblemAdvice(new MessageService()))
            .build();
    when(acceptanceService.acceptOnThread(any(UUID.class), any(AcceptCommandsCommand.class)))
        .thenReturn(
            new AcceptedCommands(
                HarnessRuntimeTestFixtures.session(),
                HarnessRuntimeTestFixtures.rootEntry(),
                HarnessRuntimeTestFixtures.thread(UUID.fromString(THREAD_ID)),
                List.of(HarnessRuntimeTestFixtures.queuedUserMessageCommand()),
                false,
                false));
    when(runtime.getThreadSnapshot(any())).thenReturn(HarnessRuntimeTestFixtures.idleSnapshot());
  }

  @Test
  void rejectsThreadNotOwnedByCurrentPrincipalBeforeAcceptance() throws Exception {
    doThrow(ResourceAccess.notFound())
        .when(resourceAccess)
        .lockThread(PRINCIPAL, UUID.fromString(THREAD_ID));

    postBatch(THREAD_ID, messageBatch(userMessageCommand(COMMAND_KEY)))
        .andExpect(status().isNotFound());

    verify(resourceAccess).lockThread(PRINCIPAL, UUID.fromString(THREAD_ID));
    verifyNoInteractions(acceptanceService, runtime);
  }

  /** 成功：owner-free 的 SET_* 混合批次映射为 path Thread + 精确 cursor 的 THREAD target，响应回读接受后的权威 Thread。 */
  @Test
  void acceptsOwnerFreeThreadBatchFromThePathAndMapsCurrentSnapshotResponse() throws Exception {
    postBatch(
            THREAD_ID,
            batch(
                "["
                    + setEnvironmentCommand(SET_COMMAND_KEY)
                    + ","
                    + userMessageElement(COMMAND_KEY)
                    + "]"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.session.sessionId").value("00000000-0000-0000-0000-000000000001"))
        .andExpect(jsonPath("$.session.name").value("session"))
        .andExpect(jsonPath("$.rootEntry.entryType").value("ROOT"))
        .andExpect(jsonPath("$.thread.threadId").value(AUTHORITATIVE_THREAD_ID))
        .andExpect(jsonPath("$.thread.name").value("thread"))
        .andExpect(jsonPath("$.acceptedCommands", hasSize(1)))
        .andExpect(jsonPath("$.acceptedCommands[0].type").value("USER_MESSAGE"))
        .andExpect(jsonPath("$.replayed").value(false));

    InOrder authorizationOrder = inOrder(transactions, resourceAccess, runtime, acceptanceService);
    authorizationOrder.verify(transactions).getTransaction(any());
    authorizationOrder.verify(resourceAccess).lockThread(PRINCIPAL, UUID.fromString(THREAD_ID));
    authorizationOrder.verify(runtime).findRootThreadId(UUID.fromString(THREAD_ID));
    authorizationOrder
        .verify(acceptanceService)
        .acceptOnThread(eq(PRINCIPAL.userId()), any(AcceptCommandsCommand.class));

    ArgumentCaptor<AcceptCommandsCommand> commandCaptor =
        ArgumentCaptor.forClass(AcceptCommandsCommand.class);
    verify(acceptanceService).acceptOnThread(eq(PRINCIPAL.userId()), commandCaptor.capture());
    verify(resourceAccess).lockThread(PRINCIPAL, UUID.fromString(THREAD_ID));
    AcceptCommandsTarget.Thread target =
        assertInstanceOf(AcceptCommandsTarget.Thread.class, commandCaptor.getValue().target());
    assertEquals(UUID.fromString(THREAD_ID), target.threadId());
    assertEquals(UUID.fromString(HEAD_ENTRY_ID), target.expectedHeadEntryId());
    assertEquals(7L, target.expectedNextCommandSequence());
    List<ThreadCommandType> acceptedTypes =
        commandCaptor.getValue().commands().stream()
            .map(command -> command.payload().type())
            .toList();
    assertEquals(
        List.of(ThreadCommandType.SET_ENVIRONMENT, ThreadCommandType.USER_MESSAGE), acceptedTypes);
    assertEquals(
        UUID.fromString(COMMAND_KEY), commandCaptor.getValue().commands().get(1).idempotencyKey());

    authorizationOrder.verify(transactions).commit(any());
    authorizationOrder.verify(runtime).getThreadSnapshot(UUID.fromString(AUTHORITATIVE_THREAD_ID));
  }

  /** 纯 USER_MESSAGE 不带 cursor：body 只带 commands，映射为无 cursor 的同 Thread 接受请求；带 cursor 即 400。 */
  @Test
  void acceptsPureUserMessageBatchWithoutCursor() throws Exception {
    postBatch(
            THREAD_ID,
            """
            {"commands":%s}
            """
                .formatted(userMessageCommand(COMMAND_KEY)))
        .andExpect(status().isAccepted());

    ArgumentCaptor<AcceptCommandsCommand> commandCaptor =
        ArgumentCaptor.forClass(AcceptCommandsCommand.class);
    verify(acceptanceService).acceptOnThread(eq(PRINCIPAL.userId()), commandCaptor.capture());
    verify(resourceAccess).lockThread(PRINCIPAL, UUID.fromString(THREAD_ID));
    AcceptCommandsTarget.Thread target =
        assertInstanceOf(AcceptCommandsTarget.Thread.class, commandCaptor.getValue().target());
    assertEquals(UUID.fromString(THREAD_ID), target.threadId());
    assertFalse(target.hasCursor());
    assertNull(target.expectedHeadEntryId());
    assertNull(target.expectedNextCommandSequence());

    postBatch(THREAD_ID, batch(userMessageCommand(COMMAND_KEY))).andExpect(status().isBadRequest());
  }

  /** 请求体必须完全 owner-free：携带 owner / target 字段即未知字段，400 且不触达 acceptance service 与 runtime。 */
  @Test
  void rejectsOwnerOrTargetFieldInBodyBeforeTouchingAcceptanceServiceOrRuntime() throws Exception {
    String ownerField =
        """
        {"type":"CHAT","chatId":"%s"}
        """.formatted(HEAD_ENTRY_ID);
    assertUnknownBatchFieldRejected("owner", ownerField);
    assertUnknownBatchFieldRejected(
        "target",
        """
        {
          "type":"NEW_THREAD",
          "sessionId":"%s",
          "startEntryId":"%s",
          "threadId":"%s",
          "yoloEnabled":false
        }
        """
            .formatted(THREAD_ID, HEAD_ENTRY_ID, HEAD_ENTRY_ID));

    verifyNoInteractions(acceptanceService, runtime);
  }

  /**
   * cursor 必须严格：path threadId / head Entry 非 canonical UUID，或 next command sequence 非正 decimal，一律
   * 400。
   */
  @Test
  void rejectsMalformedCursorBeforeTouchingAcceptanceServiceOrRuntime() throws Exception {
    String commands =
        "[" + setEnvironmentCommand(SET_COMMAND_KEY) + "," + userMessageElement(COMMAND_KEY) + "]";

    postBatch("not-a-uuid", batch(commands)).andExpect(status().isBadRequest());
    for (String malformedUuid :
        List.of("00000000-0000-0000-0000-00000000001", "00000000000000000000000000000013", "")) {
      postBatch(
              THREAD_ID,
              batchWithCursor("\"expectedHeadEntryId\":\"" + malformedUuid + "\"", commands))
          .andExpect(status().isBadRequest());
    }
    for (String malformedSequence : List.of("0", "-1", "1.5", "abc", "")) {
      postBatch(
              THREAD_ID,
              batchWithCursor(
                  "\"expectedNextCommandSequence\":\"" + malformedSequence + "\"", commands))
          .andExpect(status().isBadRequest());
    }

    // cursor 字段缺失对 SET_* 混合批次是请求错误，绝不静默回退默认值；纯消息的省略由单独用例覆盖。
    String mixedCommands =
        "[" + setEnvironmentCommand(COMMAND_KEY) + "," + userMessageElement(COMMAND_KEY) + "]";
    postBatch(
            THREAD_ID,
            """
            {"expectedNextCommandSequence":"7","commands":%s}
            """
                .formatted(mixedCommands))
        .andExpect(status().isBadRequest());
    postBatch(
            THREAD_ID,
            """
            {"expectedHeadEntryId":"%s","commands":%s}
            """
                .formatted(HEAD_ENTRY_ID, mixedCommands))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(acceptanceService, runtime);
  }

  /** 命令列表必须非空：空数组、显式 null 与字段缺失一律 400，且不触达 acceptance service 与 runtime。 */
  @Test
  void rejectsEmptyCommandsBeforeTouchingAcceptanceServiceOrRuntime() throws Exception {
    postBatch(THREAD_ID, batch("[]")).andExpect(status().isBadRequest());
    postBatch(
            THREAD_ID,
            """
            {"expectedHeadEntryId":"%s","expectedNextCommandSequence":"7"}
            """
                .formatted(HEAD_ENTRY_ID))
        .andExpect(status().isBadRequest());
    postBatch(
            THREAD_ID,
            """
            {"expectedHeadEntryId":"%s","expectedNextCommandSequence":"7","commands":null}
            """
                .formatted(HEAD_ENTRY_ID))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(acceptanceService, runtime);
  }

  /** 内部命令与未知 discriminator 在产品 HTTP surface 均返回 400。 */
  @Test
  void rejectsInternalAndUnknownCommandTypesBeforeTouchingAcceptanceServiceOrRuntime()
      throws Exception {
    for (String type : List.of("CUSTOM_MESSAGE", "NOTIFICATION", "UNKNOWN")) {
      String commands =
          """
          [{
            "type":"%s",
            "idempotencyKey":"%s"
          }]
          """
              .formatted(type, COMMAND_KEY);
      postBatch(THREAD_ID, batch(commands)).andExpect(status().isBadRequest());
    }

    verifyNoInteractions(acceptanceService, runtime);
  }

  /** 类型化拒绝经统一翻译：orchestrator 拒绝 400、缺失 Thread 404、业务冲突 409 且保留 reason，全程不回读 snapshot。 */
  @Test
  void translatesTypedRejectionsFromAcceptOnThread() throws Exception {
    when(acceptanceService.acceptOnThread(any(UUID.class), any(AcceptCommandsCommand.class)))
        .thenThrow(DomainException.validation("thread", "thread command batch rejected"));
    postBatch(THREAD_ID, messageBatch(userMessageCommand(COMMAND_KEY)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.detail").value("thread command batch rejected"));

    when(acceptanceService.acceptOnThread(any(UUID.class), any(AcceptCommandsCommand.class)))
        .thenThrow(DomainException.notFound("thread", "thread not found"));
    postBatch(THREAD_ID, messageBatch(userMessageCommand(COMMAND_KEY)))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.detail").value("thread not found"));

    when(acceptanceService.acceptOnThread(any(UUID.class), any(AcceptCommandsCommand.class)))
        .thenThrow(
            DomainException.conflict("IDEMPOTENCY_KEY_REUSED", "client command id was reused"));
    postBatch(THREAD_ID, messageBatch(userMessageCommand(COMMAND_KEY)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("conflict"))
        .andExpect(jsonPath("$.reason").value("IDEMPOTENCY_KEY_REUSED"))
        .andExpect(jsonPath("$.detail").value("client command id was reused"));

    // 类型化拒绝路径不追加 snapshot 回读；仅有根身份判定这一只读探测。
    verify(runtime, never()).getThreadSnapshot(any());
  }

  /**
   * 测试意图：自由输入/设置等人工写入只允许指向执行根；子 Thread 在映射通过后、进入 acceptance 之前以 409 拒绝，避免把根级输入落到观察树内部。内部
   * task/resume 不走本 HTTP 边界。
   */
  @Test
  void rejectsChildThreadManualBatchAsConflictBeforeAcceptance() throws Exception {
    UUID child = UUID.fromString(THREAD_ID);
    UUID root = UUID.randomUUID();
    when(runtime.findRootThreadId(child)).thenReturn(Optional.of(root));

    postBatch(THREAD_ID, messageBatch(userMessageCommand(COMMAND_KEY)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("conflict"))
        .andExpect(jsonPath("$.reason").value("MANUAL_THREAD_CONTROL_ROOT_REQUIRED"));

    verifyNoInteractions(acceptanceService);
  }

  private ResultActions postBatch(String threadId, String body) throws Exception {
    return mockMvc.perform(
        post("/api/harness/threads/" + threadId + "/command-batches")
            .contentType(MediaType.APPLICATION_JSON)
            .content(body));
  }

  private void assertUnknownBatchFieldRejected(String field, String extraValue) throws Exception {
    String body =
        """
        {
          "expectedHeadEntryId":"%s",
          "expectedNextCommandSequence":"7",
          "%s":%s,
          "commands":%s
        }
        """
            .formatted(HEAD_ENTRY_ID, field, extraValue, userMessageCommand(COMMAND_KEY));
    postBatch(THREAD_ID, body)
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.detail").value(field + " is not allowed"));
  }

  private static String batch(String commands) {
    return batchWithCursor(
        "\"expectedHeadEntryId\":\"%s\",\"expectedNextCommandSequence\":\"7\""
            .formatted(HEAD_ENTRY_ID),
        commands);
  }

  private static String messageBatch(String commands) {
    return """
        {"commands":%s}
        """.formatted(commands);
  }

  /** 组装 owner-free 请求体：cursorFields 是完整或部分的 cursor JSON 片段，commands 是命令数组。 */
  private static String batchWithCursor(String cursorFields, String commands) {
    return """
        {
          %s,
          "commands":%s
        }
        """
        .formatted(cursorFields, commands);
  }

  private static String userMessageCommand(String idempotencyKey) {
    return "[" + userMessageElement(idempotencyKey) + "]";
  }

  private static String userMessageElement(String idempotencyKey) {
    return """
        {
          "type":"USER_MESSAGE",
          "idempotencyKey":"%s",
          "contents":[{"type":"TEXT","text":"hello"}]
        }
        """
        .formatted(idempotencyKey);
  }

  private static String setEnvironmentCommand(String idempotencyKey) {
    return """
        {
          "type":"SET_ENVIRONMENT",
          "idempotencyKey":"%s",
          "environmentName":"coder"
        }
        """
        .formatted(idempotencyKey);
  }
}
