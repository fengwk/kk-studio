package fun.fengwk.kkstudio.web.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnController;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;
import fun.fengwk.kkstudio.platform.harness.local.LocalAnswerReceiptDTO;
import fun.fengwk.kkstudio.platform.harness.local.LocalQuestionController;
import fun.fengwk.kkstudio.platform.harness.local.LocalQuestionService;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.util.UUID;

/** 公开线程输入与 Local 问卷答案共享的 NUL 字段路径拒绝边界。 */
class NulRequestBoundaryHttpTest {

  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
  private static final UUID THREAD = UUID.fromString("00000000-0000-0000-0000-000000000101");
  private static final UUID RUN = UUID.fromString("00000000-0000-0000-0000-000000000102");
  private static final UUID REQUEST = UUID.fromString("00000000-0000-0000-0000-000000000103");
  private static final UUID TURN = UUID.fromString("00000000-0000-0000-0000-000000000104");
  private static final UUID KEY = UUID.fromString("00000000-0000-0000-0000-000000000105");
  private static final StudioPrincipal ACTOR =
      new StudioPrincipal(new UUID(0L, 1), "tester", StudioRole.USER);

  private HarnessTurnSubmissionService turnService;
  private LocalQuestionService questionService;
  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    turnService = mock(HarnessTurnSubmissionService.class);
    questionService = mock(LocalQuestionService.class);
    when(questionService.answer(any(), any(), any(), any(), any(), any()))
        .thenReturn(
            new LocalAnswerReceiptDTO(
                REQUEST.toString(), "question-1", LocalAnswerReceiptDTO.Status.ACCEPTED, null));
    mockMvc =
        MockMvcBuilders.standaloneSetup(
                new HarnessTurnController(turnService), new LocalQuestionController(questionService))
            .setControllerAdvice(new ProblemAdvice(new MessageService()))
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .setMessageConverters(StrictHttpJsonMapperTestSupport.httpMessageConverter())
            .defaultRequest(get("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, ACTOR))
            .build();
  }

  @Test
  void threadInputTextWithNulReturns400WithFieldPath() throws Exception {
    ObjectNode request = NODES.objectNode();
    request.put("turnId", TURN.toString());
    request
        .putArray("contents")
        .addObject()
        .put("type", "TEXT")
        .put("text", "a\u0000b");
    String body = StrictHttpJsonMapperTestSupport.get().writeValueAsString(request);

    mockMvc
        .perform(
            post("/api/harness/threads/{threadId}/turns", THREAD)
                .header("Idempotency-Key", KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andExpect(status().isBadRequest())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.detail").value("contents[0].text must not contain NUL"));
    verifyNoInteractions(turnService);
  }

  @Test
  void localQuestionAnswerWithNulNestedValueOrKeyReturns400WithFieldPath() throws Exception {
    ObjectNode nested = NODES.objectNode();
    nested.putObject("response").put("note", "a\u0000b");
    assertLocalAnswerRejected(nested, "answer.response.note must not contain NUL");

    ObjectNode keyed = NODES.objectNode();
    keyed.put("bad\u0000key", "v");
    assertLocalAnswerRejected(keyed, "answer.bad\u0000key must not contain NUL");
    verifyNoInteractions(questionService);
  }

  private void assertLocalAnswerRejected(ObjectNode answer, String detail) throws Exception {
    ObjectNode request = NODES.objectNode();
    request.put("requestId", REQUEST.toString());
    request.put("questionId", "question-1");
    request.set("answer", answer);
    String body = StrictHttpJsonMapperTestSupport.get().writeValueAsString(request);

    mockMvc
        .perform(
            post(
                    "/api/harness/threads/{threadId}/local-turns/{runId}/question", THREAD, RUN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andExpect(status().isBadRequest())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.detail").value(detail));
  }
}
