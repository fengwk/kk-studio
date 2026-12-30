package fun.fengwk.kkstudio.web.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.CancelledThreadInput;
import fun.fengwk.kkstudio.harness.api.thread.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitAbandonment.Target;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Thread 人工写端点：abandon、compact、yolo、stop 与执行根守卫。 */
class HarnessThreadControllerMutationTest extends HarnessThreadControllerTestSupport {

  private static final UUID STOP_REQUEST_ID = new UUID(0, 9);

  /** 意图：放弃执行确认严格解析字符串版本并返回最新快照，不限制目标必须为执行根。 */
  @Test
  void abandonExecutionMapsVersionAndReturnsSnapshotForChildThread() throws Exception {
    var target = new Target(id(1), id(8), activeTurn);
    when(runtime.findExecutionAbandonmentTarget(id(7), id(9))).thenReturn(Optional.of(target));
    when(runtime.getThreadSnapshot(id(7)))
        .thenReturn(HarnessRuntimeTestFixtures.idleSnapshot(id(7)));

    mockMvc
        .perform(
            post("/api/harness/threads/" + idText(7) + "/executions/" + idText(9) + "/abandon")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":\"4\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.thread.threadId").value(idText(7)))
        .andExpect(jsonPath("$.thread.version").value("3"));

    var order = inOrder(turnAuthorization, runtime);
    order.verify(runtime).findExecutionAbandonmentTarget(id(7), id(9));
    order.verify(turnAuthorization).lockActive(PRINCIPAL.userId(), id(1), activeTurn);
    order.verify(runtime).abandonExecution(id(7), id(9), PRINCIPAL.userId(), target, 4L);
  }

  @Test
  void revokedOriginalActorCannotAbandonEvenWithVisibleThread() throws Exception {
    var target = new Target(id(1), id(8), activeTurn);
    when(runtime.findExecutionAbandonmentTarget(id(7), id(9))).thenReturn(Optional.of(target));
    doThrow(DomainException.conflict("TURN_AUTHORIZATION_CHANGED", "revoked"))
        .when(turnAuthorization)
        .lockActive(PRINCIPAL.userId(), id(1), activeTurn);
    mockMvc
        .perform(
            post("/api/harness/threads/" + idText(7) + "/executions/" + idText(9) + "/abandon")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":\"4\"}"))
        .andExpect(status().isConflict());
    verify(runtime, never()).abandonExecution(id(7), id(9), PRINCIPAL.userId(), target, 4L);
  }

  /** 撤权后人工控制不得查询执行根、写入或回读。 */
  @Test
  void revokedMemberCannotUpdateYolo() throws Exception {
    doThrow(DomainException.conflict("TURN_AUTHORIZATION_CHANGED", "revoked"))
        .when(turnAuthorization)
        .lockActive(PRINCIPAL.userId(), id(1), activeTurn);

    mockMvc
        .perform(
            put("/api/harness/threads/" + idText(1) + "/yolo")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"controlId\":\"" + idText(500) + "\",\"yoloEnabled\":true}"))
        .andExpect(status().isConflict());

    verify(runtime).requireThreadTurnIdentity(id(1), id(500));
    verify(runtime, never()).setTurnYolo(id(1), id(500), PRINCIPAL.userId(), true);
    verify(runtime, never()).getCurrentThreadSnapshot(id(1));
  }

  /** 意图：非字符串/非规范版本与非 canonical Long 在调用 Runtime 前以 400 拒绝。 */
  @Test
  void abandonExecutionRejectsMalformedRequestBeforeRuntime() throws Exception {
    for (String body :
        List.of(
            "{\"expectedVersion\":4}",
            "{\"expectedVersion\":\"-1\"}",
            "{\"expectedVersion\":\"4.0\"}",
            "{\"expectedVersion\":\"4\",\"unknown\":true}")) {
      mockMvc
          .perform(
              post("/api/harness/threads/" + idText(7) + "/executions/" + idText(9) + "/abandon")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(body))
          .andExpect(status().isBadRequest());
    }
    mockMvc
        .perform(
            post("/api/harness/threads/not-a-uuid/executions/" + idText(9) + "/abandon")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":\"4\"}"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(runtime, requestSummaryService, interactionService);
  }

  /** 意图：压缩请求只接受一个 target；缺失、重复与旧 expectedVersion 均在 Runtime 前以 400 拒绝。 */
  @Test
  void compactRequiresExactlyOneTargetAndRejectsOldVersionField() throws Exception {
    for (String body :
        List.of(
            "{}",
            "{\"expectedHeadEntryId\":\"" + idText(2) + "\",\"controlId\":\"" + idText(3) + "\"}",
            "{\"expectedVersion\":\"3\"}",
            "{\"expectedHeadEntryId\":\"not-a-uuid\"}")) {
      mockMvc
          .perform(
              post("/api/harness/threads/" + idText(1) + "/compact")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(body))
          .andExpect(status().isBadRequest());
    }

    mockMvc
        .perform(
            post("/api/harness/threads/not-a-uuid/compact")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedHeadEntryId\":\"" + idText(2) + "\"}"))
        .andExpect(status().isBadRequest());
    verifyNoInteractions(runtime);
  }

  /** 意图：验证 PUT /api/harness/threads/{threadId}/yolo 直接更新 YOLO policy 并返回权威当前 Thread。 */
  @Test
  void yoloUpdatesPolicyAndReturnsCurrentThread() throws Exception {
    when(runtime.setTurnYolo(id(1), id(500), PRINCIPAL.userId(), true))
        .thenReturn(HarnessRuntimeTestFixtures.thread(id(1)));
    when(runtime.getCurrentThreadSnapshot(id(1)))
        .thenReturn(HarnessRuntimeTestFixtures.idleSnapshot());

    mockMvc
        .perform(
            put("/api/harness/threads/" + idText(1) + "/yolo")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"controlId\":\"" + idText(500) + "\",\"yoloEnabled\":true}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.threadId").value(idText(1)))
        .andExpect(jsonPath("$.status").value("IDLE"));

    verify(turnAuthorization).lockActive(PRINCIPAL.userId(), id(1), activeTurn);
    verify(runtime).setTurnYolo(id(1), id(500), PRINCIPAL.userId(), true);
  }

  @Test
  void idleYoloUsesTurnStartAuthorizationBeforeChangingPolicy() throws Exception {
    var thread = HarnessRuntimeTestFixtures.thread(id(1));
    when(runtime.setThreadYolo(id(1), PRINCIPAL.userId(), true)).thenReturn(thread);
    when(runtime.getCurrentThreadSnapshot(id(1)))
        .thenReturn(HarnessRuntimeTestFixtures.idleSnapshot());

    mockMvc
        .perform(
            put("/api/harness/threads/" + idText(1) + "/yolo")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"yoloEnabled\":true}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.threadId").value(idText(1)));

    var order = inOrder(turnAuthorization, runtime);
    order.verify(turnAuthorization).lockStart(PRINCIPAL.userId(), id(1));
    order.verify(runtime).setThreadYolo(id(1), PRINCIPAL.userId(), true);
  }

  @Test
  void idleYoloRejectsCallerWhoMayNotStartTurn() throws Exception {
    doThrow(DomainException.notFound("thread"))
        .when(turnAuthorization)
        .lockStart(PRINCIPAL.userId(), id(1));

    mockMvc
        .perform(
            put("/api/harness/threads/" + idText(1) + "/yolo")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"yoloEnabled\":true}"))
        .andExpect(status().isNotFound());

    verifyNoInteractions(runtime);
  }

  @Test
  void yoloRequiresPolicyBeforeAuthorization() throws Exception {
    mockMvc
        .perform(
            put("/api/harness/threads/" + idText(1) + "/yolo")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"controlId\":\"" + idText(500) + "\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.detail").value("yoloEnabled is required"));
    verifyNoInteractions(turnAuthorization, visibility, runtime);
  }

  /** 非布尔值、缺失策略与未知字段均在控制面变更之前拒绝。 */
  @Test
  void yoloRejectsMalformedPolicyRequestsBeforeRuntimeMutation() throws Exception {
    for (String body :
        List.of(
            "{}",
            "{\"controlId\":\"" + idText(500) + "\",\"yoloEnabled\":null}",
            "{\"controlId\":\"" + idText(500) + "\",\"yoloEnabled\":\"true\"}",
            "{\"controlId\":\"" + idText(500) + "\",\"yoloEnabled\":1}",
            "{\"controlId\":\"" + idText(500) + "\",\"yoloEnabled\":true,\"unknown\":true}")) {
      mockMvc
          .perform(
              put("/api/harness/threads/" + idText(1) + "/yolo")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(body))
          .andExpect(status().isBadRequest());
    }
    verifyNoInteractions(runtime);
  }

  /** 意图：非 canonical threadId 在 runtime 变更之前以 400 拒绝。 */
  @Test
  void yoloRejectsNonCanonicalThreadIdBeforeRuntimeMutation() throws Exception {
    mockMvc
        .perform(
            put("/api/harness/threads/not-a-uuid/yolo")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"controlId\":\"" + idText(500) + "\",\"yoloEnabled\":true}"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(runtime);
  }

  @Test
  void cancelNativeJobRequiresSourceAndCanonicalControlId() throws Exception {
    String controlId = "9007199254740993";
    String path = "/api/harness/threads/" + idText(1) + "/jobs/cancel";
    for (String invalid :
        List.of("null", controlId, "\"not-a-number\"", "\"0" + controlId + "\"")) {
      mockMvc
          .perform(
              post(path)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"source\":\"NATIVE\",\"jobId\":\".\",\"controlId\":" + invalid + "}"))
          .andExpect(status().isBadRequest());
    }
    mockMvc
        .perform(
            post(path)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"jobId\":\".\",\"controlId\":\"" + controlId + "\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.detail").value("source is required"));
    String target = "{\"source\":\"NATIVE\",\"controlId\":\"" + controlId + "\"";
    for (String invalid :
        List.of(
            "null",
            "123",
            "\" \"",
            "\"a\\u0000b\"",
            "\"a\\u0085b\"",
            "\"" + "界".repeat(86) + "\"")) {
      mockMvc
          .perform(
              post(path)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(target + ",\"jobId\":" + invalid + "}"))
          .andExpect(status().isBadRequest());
    }
    mockMvc
        .perform(post(path).contentType(MediaType.APPLICATION_JSON).content(target + "}"))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            post("/api/harness/threads/" + idText(1) + "/jobs/job-1/cancel")
                .contentType(MediaType.APPLICATION_JSON)
                .content(target + ",\"jobId\":\"job-1\"}"))
        .andExpect(status().isNotFound());
    verifyNoInteractions(runtime, visibility);

    var order = inOrder(visibility, runtime);
    for (String jobId : List.of(".", "..", " job/1 ")) {
      mockMvc
          .perform(
              post(path)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(target + ",\"jobId\":\"" + jobId + "\"}"))
          .andExpect(status().isNoContent());
      order.verify(visibility).lockThread(PRINCIPAL, id(1));
      order
          .verify(runtime)
          .cancelJob(id(1), JobSource.NATIVE, jobId, PRINCIPAL.userId(), Long.valueOf(controlId));
    }
  }

  /** Thread control writes require the active turn's current Chat Space authorization. */
  @Test
  void yoloAndStopAreRejectedWhenTurnAuthorizationIsRevoked() throws Exception {
    Long child = id(7);
    Long root = id(1);
    when(runtime.findRootThreadId(child)).thenReturn(Optional.of(root));
    doThrow(DomainException.conflict("TURN_AUTHORIZATION_CHANGED", "revoked"))
        .when(turnAuthorization)
        .lockActive(PRINCIPAL.userId(), child, activeTurn);
    doThrow(DomainException.conflict("TURN_AUTHORIZATION_CHANGED", "revoked"))
        .when(turnAuthorization)
        .lockActiveForStop(PRINCIPAL.userId(), root, activeTurn);

    mockMvc
        .perform(
            put("/api/harness/threads/" + idText(7) + "/yolo")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"controlId\":\"" + idText(500) + "\",\"yoloEnabled\":true}"))
        .andExpect(status().isConflict());
    mockMvc
        .perform(
            post("/api/harness/threads/" + idText(7) + "/stop")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"controlId\":\""
                        + idText(500)
                        + "\",\"stopRequestId\":\""
                        + STOP_REQUEST_ID
                        + "\",\"expectedVersion\":\"3\"}"))
        .andExpect(status().isConflict());

    verify(turnAuthorization).lockActive(PRINCIPAL.userId(), child, activeTurn);
    verify(turnAuthorization).lockActiveForStop(PRINCIPAL.userId(), root, activeTurn);
    verify(runtime, never()).setTurnYolo(child, id(500), PRINCIPAL.userId(), true);
    verify(runtime, never()).stopTurn(any(TurnStopCommand.class));
  }

  @Test
  void legacyTurnIdFieldIsRejectedWithoutAlias() throws Exception {
    String c = idText(500);
    String oldOnly = "{\"turnId\":\"" + c + "\"";
    String both = "{\"controlId\":\"" + c + "\",\"turnId\":\"" + c + "\"";

    for (String prefix : List.of(oldOnly, both)) {
      mockMvc
          .perform(
              put("/api/harness/threads/" + idText(1) + "/yolo")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(prefix + ",\"yoloEnabled\":true}"))
          .andExpect(status().isBadRequest());
      mockMvc
          .perform(
              post("/api/harness/threads/" + idText(1) + "/stop")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      prefix
                          + ",\"stopRequestId\":\""
                          + STOP_REQUEST_ID
                          + "\",\"expectedVersion\":\"3\"}"))
          .andExpect(status().isBadRequest());
      mockMvc
          .perform(
              post("/api/harness/threads/" + idText(1) + "/compact")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(prefix + "}"))
          .andExpect(status().isBadRequest());
      mockMvc
          .perform(
              post("/api/harness/threads/" + idText(1) + "/jobs/cancel")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(prefix + ",\"source\":\"NATIVE\",\"jobId\":\"job-1\"}"))
          .andExpect(status().isBadRequest());
      mockMvc
          .perform(
              put("/api/harness/threads/"
                      + idText(1)
                      + "/tool-invocations/"
                      + idText(9)
                      + "/approval")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      prefix
                          + ",\"decision\":\"ALLOW\",\"decisionId\":\""
                          + new UUID(0, 8)
                          + "\"}"))
          .andExpect(status().isBadRequest());
    }

    verifyNoInteractions(runtime, interactionService);
  }

  /** 意图：验证 POST stop 返回聚合回执与可恢复草稿，且回读权威快照。 */
  @Test
  void stopReturnsAggregatedReceiptAndCancelledInputs() throws Exception {
    UUID inputKey = new UUID(0, 50);
    when(runtime.findRootThreadId(id(1))).thenReturn(Optional.of(id(1)));
    when(runtime.stopTurn(any(TurnStopCommand.class)))
        .thenReturn(
            new StopResult(
                false,
                HarnessRuntimeTestFixtures.thread(id(1)),
                List.of(
                    new StoppedThreadReceipt(
                        id(1),
                        STOP_REQUEST_ID,
                        id(6),
                        2,
                        List.of(
                            new CancelledThreadInput(
                                1L,
                                inputKey,
                                new UserMessageCommandPayload(AgentMessage.user("hello")))),
                        JobCancelReason.USER,
                        PRINCIPAL.userId(),
                        id(500)))));
    when(runtime.getCurrentThreadSnapshot(id(1)))
        .thenReturn(HarnessRuntimeTestFixtures.idleSnapshot());
    mockMvc
        .perform(
            post("/api/harness/threads/" + idText(1) + "/stop")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"controlId\":\""
                        + idText(500)
                        + "\",\"stopRequestId\":\""
                        + STOP_REQUEST_ID
                        + "\",\"expectedVersion\":\"3\"}"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.status").value("STOPPED"))
        .andExpect(jsonPath("$.stoppedThreads[0].threadId").value(idText(1)))
        .andExpect(jsonPath("$.stoppedThreads[0].stopRequestId").value(STOP_REQUEST_ID.toString()))
        .andExpect(jsonPath("$.stoppedThreads[0].stopBoundaryEntryId").value(idText(6)))
        .andExpect(jsonPath("$.stoppedThreads[0].cancelledCommandCount").value(2))
        .andExpect(jsonPath("$.stoppedThreads[0].cancelledInputs[0].sequence").value("1"))
        .andExpect(
            jsonPath("$.stoppedThreads[0].cancelledInputs[0].idempotencyKey")
                .value(inputKey.toString()))
        .andExpect(jsonPath("$.stoppedThreads[0].cancelledInputs[0].type").value("USER_MESSAGE"))
        .andExpect(
            jsonPath("$.stoppedThreads[0].cancelledInputs[0].payload.message.contents[0].text")
                .value("hello"));
    verify(turnAuthorization).lockActiveForStop(PRINCIPAL.userId(), id(1), activeTurn);
    verify(runtime)
        .stopTurn(new TurnStopCommand(id(1), PRINCIPAL.userId(), id(500), STOP_REQUEST_ID, 3L));
  }
}
