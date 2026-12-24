package fun.fengwk.kkstudio.web.controller;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessRequestSummaryDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessRequestSummaryMessageDTO;

import java.util.List;

/** Thread 的请求摘要只读端点。 */
class HarnessRequestSummaryControllerTest extends HarnessThreadControllerTestSupport {

  /** 意图：GET 请求摘要不带草稿入参，响应恰好包含 messages 且不触碰 Runtime。 */
  @Test
  void requestSummaryReturnsExactMessagesWithoutTouchingRuntime() throws Exception {
    HarnessRequestSummaryDTO summary = new HarnessRequestSummaryDTO();
    summary.setMessages(
        List.of(message(AgentMessageRole.USER, 1), message(AgentMessageRole.ASSISTANT, 2)));
    when(requestSummaryService.getThreadRequestSummary(PRINCIPAL.userId(), id(1)))
        .thenReturn(summary);

    mockMvc
        .perform(get("/api/harness/builtin/threads/" + idText(1) + "/request-summary"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$", aMapWithSize(1)))
        .andExpect(jsonPath("$.messages", hasSize(2)))
        .andExpect(jsonPath("$.messages[0]", aMapWithSize(2)))
        .andExpect(jsonPath("$.messages[0].role").value("USER"))
        .andExpect(jsonPath("$.messages[0].contentCount").value(1))
        .andExpect(jsonPath("$.messages[1].role").value("ASSISTANT"))
        .andExpect(jsonPath("$.messages[1].contentCount").value(2));

    verify(visibility).requireThread(PRINCIPAL, id(1));
    verify(requestSummaryService).getThreadRequestSummary(PRINCIPAL.userId(), id(1));
    verifyNoInteractions(runtime);
  }

  /** 意图：空闲或非所有者读取时 messages 显式序列化为 null。 */
  @Test
  void requestSummarySerializesIdleThreadWithNullMessages() throws Exception {
    HarnessRequestSummaryDTO idle = new HarnessRequestSummaryDTO();
    when(requestSummaryService.getThreadRequestSummary(PRINCIPAL.userId(), id(1))).thenReturn(idle);

    mockMvc
        .perform(get("/api/harness/builtin/threads/" + idText(1) + "/request-summary"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$", aMapWithSize(1)))
        .andExpect(jsonPath("$.messages").value(nullValue()));

    verify(requestSummaryService).getThreadRequestSummary(PRINCIPAL.userId(), id(1));
    verifyNoInteractions(runtime);
  }

  /** 意图：非法 threadId 在到达摘要服务前以 400 拒绝，不产生任何查询副作用。 */
  @Test
  void requestSummaryRejectsMalformedThreadId() throws Exception {
    mockMvc
        .perform(get("/api/harness/builtin/threads/not-a-uuid/request-summary"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(requestSummaryService);
    verifyNoInteractions(runtime);
  }

  private static HarnessRequestSummaryMessageDTO message(AgentMessageRole role, int contentCount) {
    HarnessRequestSummaryMessageDTO dto = new HarnessRequestSummaryMessageDTO();
    dto.setRole(role);
    dto.setContentCount(contentCount);
    return dto;
  }
}
