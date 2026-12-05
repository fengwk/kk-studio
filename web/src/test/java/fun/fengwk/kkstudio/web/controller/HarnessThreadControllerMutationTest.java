package fun.fengwk.kkstudio.web.controller;

import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.CancelledThreadInput;
import fun.fengwk.kkstudio.harness.api.CompactThreadResult;
import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitAbandonment.Target;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Thread 人工写端点：abandon、compact、yolo、stop 与执行根守卫。 */
class HarnessThreadControllerMutationTest extends HarnessThreadControllerTestSupport {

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
        .andExpect(jsonPath("$.version").value("3"));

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
                .content("{\"turnId\":\"" + idText(500) + "\",\"yoloEnabled\":true}"))
        .andExpect(status().isConflict());

    verify(runtime).findActiveTurn(id(1));
    verify(runtime, never()).setTurnYolo(id(1), id(500), PRINCIPAL.userId(), true);
    verify(runtime, never()).getThreadSnapshot(id(1));
  }

  /** 意图：非字符串/非规范版本与非 canonical UUID 在调用 Runtime 前以 400 拒绝。 */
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

    verifyNoInteractions(runtime, modelRequestDebugService, interactionService);
  }

  /**
   * 意图：验证 POST /api/harness/threads/{threadId}/compact 调用受 version 保护的手动压缩并返回 HTTP 202 Accepted。
   */
  @Test
  void compactCallsInjectedHarnessRuntimeWithVersionFenceAndMapsCommitResult() throws Exception {
    when(runtime.compactThread(any(CompactThreadCommand.class)))
        .thenReturn(new CompactThreadResult(HarnessRuntimeTestFixtures.thread(id(1)), id(2), null));
    when(runtime.getThreadSnapshot(id(1))).thenReturn(HarnessRuntimeTestFixtures.idleSnapshot());

    mockMvc
        .perform(
            post("/api/harness/threads/" + idText(1) + "/compact")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":\"3\"}"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.thread.threadId").value(idText(1)))
        .andExpect(jsonPath("$.turnStartEntryId").value(idText(2)))
        .andExpect(jsonPath("$.childThreadId").value(nullValue()));

    ArgumentCaptor<CompactThreadCommand> captor =
        ArgumentCaptor.forClass(CompactThreadCommand.class);
    verify(runtime).compactThread(captor.capture());
    assertEquals(id(1), captor.getValue().threadId());
    assertEquals(3L, captor.getValue().expectedVersion());
  }

  /** 意图：验证手动压缩冲突时正确映射 MANUAL_COMPACTION_UNAVAILABLE 错误。 */
  @Test
  void compactConflictPreservesManualUnavailableReason() throws Exception {
    when(runtime.compactThread(any(CompactThreadCommand.class)))
        .thenThrow(
            DomainException.conflict(
                "MANUAL_COMPACTION_UNAVAILABLE", "manual compaction is disabled"));

    mockMvc
        .perform(
            post("/api/harness/threads/" + idText(1) + "/compact")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":\"3\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("conflict"))
        .andExpect(jsonPath("$.reason").value("MANUAL_COMPACTION_UNAVAILABLE"));
  }

  /** 意图：验证手动压缩拒绝非字符串 version。 */
  @Test
  void compactRejectsNonStringVersionAtTheHttpBoundary() throws Exception {
    mockMvc
        .perform(
            post("/api/harness/threads/" + idText(1) + "/compact")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":3}"))
        .andExpect(status().isBadRequest());
    verify(runtime, never()).compactThread(any(CompactThreadCommand.class));
  }

  /** 意图：非 canonical threadId 在 runtime 变更之前以 400 拒绝。 */
  @Test
  void compactRejectsNonCanonicalThreadIdBeforeRuntimeMutation() throws Exception {
    mockMvc
        .perform(
            post("/api/harness/threads/not-a-uuid/compact")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":\"3\"}"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(runtime);
  }

  /** 意图：已移除的名称更新端点返回 404，且不访问 Runtime。 */
  @Test
  void removedThreadNameEndpointReturnsNotFoundWithoutRuntimeInteraction() throws Exception {
    mockMvc
        .perform(
            put("/api/harness/threads/" + idText(1) + "/name")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"ok\"}"))
        .andExpect(status().isNotFound());

    verifyNoInteractions(runtime);
  }

  /** 意图：验证 PUT /api/harness/threads/{threadId}/yolo 直接更新 YOLO policy 并返回权威当前 Thread。 */
  @Test
  void yoloUpdatesPolicyAndReturnsCurrentThread() throws Exception {
    when(runtime.setTurnYolo(id(1), id(500), PRINCIPAL.userId(), true))
        .thenReturn(HarnessRuntimeTestFixtures.thread(id(1)));
    when(runtime.getThreadSnapshot(id(1))).thenReturn(HarnessRuntimeTestFixtures.idleSnapshot());

    mockMvc
        .perform(
            put("/api/harness/threads/" + idText(1) + "/yolo")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"turnId\":\"" + idText(500) + "\",\"yoloEnabled\":true}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.threadId").value(idText(1)))
        .andExpect(jsonPath("$.status").value("IDLE"));

    verify(turnAuthorization).lockActive(PRINCIPAL.userId(), id(1), activeTurn);
    verify(runtime).setTurnYolo(id(1), id(500), PRINCIPAL.userId(), true);
  }

  /** 非布尔值、缺失策略与未知字段均在控制面变更之前拒绝。 */
  @Test
  void yoloRejectsMalformedPolicyRequestsBeforeRuntimeMutation() throws Exception {
    for (String body :
        List.of(
            "{}",
            "{\"turnId\":\"" + idText(500) + "\"}",
            "{\"turnId\":\"" + idText(500) + "\",\"yoloEnabled\":null}",
            "{\"turnId\":\"" + idText(500) + "\",\"yoloEnabled\":\"true\"}",
            "{\"turnId\":\"" + idText(500) + "\",\"yoloEnabled\":1}",
            "{\"turnId\":\"" + idText(500) + "\",\"yoloEnabled\":true,\"unknown\":true}")) {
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
                .content("{\"turnId\":\"" + idText(500) + "\",\"yoloEnabled\":true}"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(runtime);
  }

  /** Thread control writes require the active turn's current Chat Space authorization. */
  @Test
  void yoloAndStopAreRejectedWhenTurnAuthorizationIsRevoked() throws Exception {
    UUID child = id(7);
    doThrow(DomainException.conflict("TURN_AUTHORIZATION_CHANGED", "revoked"))
        .when(turnAuthorization)
        .lockActive(PRINCIPAL.userId(), child, activeTurn);

    mockMvc
        .perform(
            put("/api/harness/threads/" + idText(7) + "/yolo")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"turnId\":\"" + idText(500) + "\",\"yoloEnabled\":true}"))
        .andExpect(status().isConflict());
    mockMvc
        .perform(
            post("/api/harness/threads/" + idText(7) + "/stop")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"turnId\":\""
                        + idText(500)
                        + "\",\"stopRequestId\":\""
                        + idText(9)
                        + "\",\"expectedVersion\":\"3\"}"))
        .andExpect(status().isConflict());

    verify(turnAuthorization, times(2)).lockActive(PRINCIPAL.userId(), child, activeTurn);
    verify(runtime, never()).setTurnYolo(child, id(500), PRINCIPAL.userId(), true);
    verify(runtime, never()).stopTurn(any(TurnStopCommand.class));
  }

  /** 意图：验证 POST stop 返回聚合回执与可恢复草稿，且回读权威快照。 */
  @Test
  void stopReturnsAggregatedReceiptAndCancelledInputs() throws Exception {
    when(runtime.stopTurn(any(TurnStopCommand.class)))
        .thenReturn(
            new StopResult(
                false,
                HarnessRuntimeTestFixtures.thread(id(1)),
                List.of(
                    new StoppedThreadReceipt(
                        id(1),
                        id(9),
                        id(6),
                        2,
                        List.of(
                            new CancelledThreadInput(
                                1L,
                                id(50),
                                new UserMessageCommandPayload(AgentMessage.user("hello"))))))));
    when(runtime.getThreadSnapshot(id(1))).thenReturn(HarnessRuntimeTestFixtures.idleSnapshot());
    mockMvc
        .perform(
            post("/api/harness/threads/" + idText(1) + "/stop")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"turnId\":\""
                        + idText(500)
                        + "\",\"stopRequestId\":\""
                        + idText(9)
                        + "\",\"expectedVersion\":\"3\"}"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.status").value("STOPPED"))
        .andExpect(jsonPath("$.stoppedThreads[0].threadId").value(idText(1)))
        .andExpect(jsonPath("$.stoppedThreads[0].stopRequestId").value(idText(9)))
        .andExpect(jsonPath("$.stoppedThreads[0].stoppedTurnEndEntryId").value(idText(6)))
        .andExpect(jsonPath("$.stoppedThreads[0].cancelledCommandCount").value(2))
        .andExpect(jsonPath("$.stoppedThreads[0].cancelledInputs[0].sequence").value("1"))
        .andExpect(
            jsonPath("$.stoppedThreads[0].cancelledInputs[0].idempotencyKey").value(idText(50)))
        .andExpect(jsonPath("$.stoppedThreads[0].cancelledInputs[0].type").value("USER_MESSAGE"))
        .andExpect(
            jsonPath("$.stoppedThreads[0].cancelledInputs[0].payload.message.contents[0].text")
                .value("hello"));
    verify(turnAuthorization).lockActive(PRINCIPAL.userId(), id(1), activeTurn);
    verify(runtime).stopTurn(any(TurnStopCommand.class));
  }
}
