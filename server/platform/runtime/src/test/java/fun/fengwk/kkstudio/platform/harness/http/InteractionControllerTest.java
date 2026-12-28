package fun.fengwk.kkstudio.platform.harness.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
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
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import fun.fengwk.kkstudio.harness.api.ToolInputAcceptance;
import fun.fengwk.kkstudio.harness.api.TurnToolInputSubmissionCommand;
import fun.fengwk.kkstudio.harness.api.tool.ToolInputReceipt;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionPageDTO;
import fun.fengwk.kkstudio.platform.interaction.InteractionQueryService;
import fun.fengwk.kkstudio.platform.interaction.InteractionService;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 待处理交互列表与工具调用输入路由的形状。 */
class InteractionControllerTest {

  private static final UUID THREAD = new UUID(0L, 101);
  private static final UUID INVOCATION = new UUID(0L, 100);
  private static final UUID ACTOR = new UUID(0L, 1);
  private static final StudioPrincipal PRINCIPAL = new StudioPrincipal(ACTOR, StudioRole.USER);
  private static final UUID SUBMISSION = new UUID(0L, 102);
  private static final UUID TURN = new UUID(0L, 103);

  private InteractionQueryService queryService;
  private InteractionService interactionService;
  private MockMvc mvc;

  @BeforeEach
  void setUp() {
    queryService = mock(InteractionQueryService.class);
    interactionService = mock(InteractionService.class);
    mvc =
        MockMvcBuilders.standaloneSetup(new InteractionController(queryService, interactionService))
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .defaultRequest(
                get("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, PRINCIPAL))
            .build();
  }

  @Test
  void listsInteractionsWithDefaultLimitAndUnionDiscriminators() throws Exception {
    // 默认 limit=50；每个条目只携带自身形态的字段，判别属性为 type。
    InteractionPageDTO page = new InteractionPageDTO();
    page.setItems(
        List.of(
            new InteractionDTO.Input(
                INVOCATION.toString(),
                THREAD.toString(),
                "session-1",
                THREAD.toString(),
                "workspace-1",
                "call-1",
                "ask_user",
                "{\"questions\":[]}",
                Instant.parse("2026-03-01T10:00:00Z")),
            new InteractionDTO.EnvironmentWait(
                THREAD.toString(),
                "workspace-1",
                "env-1",
                "dev",
                2,
                Instant.parse("2026-03-01T10:00:01Z"))));
    when(queryService.listInteractions(PRINCIPAL, null, null, 50)).thenReturn(page);

    mvc.perform(get("/api/harness/interactions"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].type").value("INPUT"))
        .andExpect(jsonPath("$.items[0].toolInvocationId").value(INVOCATION.toString()))
        .andExpect(jsonPath("$.items[0].threadId").value(THREAD.toString()))
        .andExpect(jsonPath("$.items[0].spaceId").value("workspace-1"))
        .andExpect(jsonPath("$.items[0].source").doesNotExist())
        .andExpect(jsonPath("$.items[0].owner").doesNotExist())
        .andExpect(jsonPath("$.items[0].argumentsJson").value("{\"questions\":[]}"))
        .andExpect(jsonPath("$.items[0].createdAt").hasJsonPath())
        .andExpect(jsonPath("$.items[0].waitingCount").doesNotExist())
        .andExpect(jsonPath("$.items[1].type").value("ENVIRONMENT_WAIT"))
        .andExpect(jsonPath("$.items[1].environmentId").value("env-1"))
        .andExpect(jsonPath("$.items[1].waitingCount").value(2))
        .andExpect(jsonPath("$.items[1].toolInvocationId").doesNotExist());

    verify(queryService).listInteractions(PRINCIPAL, null, null, 50);
  }

  @Test
  void passesRootCursorAndLimitAsTypedParameters() throws Exception {
    UUID root = new UUID(0L, 7);
    when(queryService.listInteractions(PRINCIPAL, root, "1772445600000:" + INVOCATION, 20))
        .thenReturn(new InteractionPageDTO());

    mvc.perform(
            get("/api/harness/interactions")
                .param("rootThreadId", root.toString())
                .param("cursor", "1772445600000:" + INVOCATION)
                .param("limit", "20"))
        .andExpect(status().isOk());

    verify(queryService).listInteractions(PRINCIPAL, root, "1772445600000:" + INVOCATION, 20);
  }

  @Test
  void rejectsMalformedPathOrQueryValuesBeforeTheService() throws Exception {
    mvc.perform(get("/api/harness/interactions").param("rootThreadId", "not-a-uuid"))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/api/harness/interactions").param("limit", "many"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(queryService);
  }

  @Test
  void answersAreSubmittedForThePathInvocationWithTheAuthenticatedActor() throws Exception {
    ToolInputAcceptance acceptance =
        new ToolInputAcceptance(
            THREAD,
            INVOCATION,
            new ToolInputReceipt(SUBMISSION, ACTOR, Instant.parse("2026-03-01T10:00:00Z")),
            false);
    when(interactionService.submitInput(any(), any())).thenReturn(acceptance);

    mvc.perform(
            post(
                    "/api/harness/threads/{threadId}/tool-invocations/{toolInvocationId}/input",
                    THREAD,
                    INVOCATION)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"type":"ANSWER","submissionId":"%s","controlId":"%s","questionId":"%s","answers":[["optionA","optionB"],["optionC"]]}
                    """
                        .formatted(SUBMISSION, TURN, INVOCATION))
                .requestAttr(
                    StudioBrowserSession.PRINCIPAL_ATTRIBUTE,
                    new StudioPrincipal(ACTOR, StudioRole.USER)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.threadId").value(THREAD.toString()))
        .andExpect(jsonPath("$.toolInvocationId").value(INVOCATION.toString()))
        .andExpect(jsonPath("$.submissionId").value(SUBMISSION.toString()))
        .andExpect(jsonPath("$.actorId").value(ACTOR.toString()))
        .andExpect(jsonPath("$.materialized").value(false));

    ArgumentCaptor<TurnToolInputSubmissionCommand> captor =
        ArgumentCaptor.forClass(TurnToolInputSubmissionCommand.class);
    verify(interactionService)
        .submitInput(eq(new StudioPrincipal(ACTOR, StudioRole.USER)), captor.capture());
    TurnToolInputSubmissionCommand command = captor.getValue();
    assertEquals(THREAD, command.threadId());
    assertEquals(INVOCATION, command.questionId());
    assertEquals(TURN, command.controlId());
    assertEquals(SUBMISSION, command.submissionId());
    assertEquals(ACTOR, command.actorId());
    assertFalse(command.declined());
    assertEquals(List.of(List.of("optionA", "optionB"), List.of("optionC")), command.answers());
  }

  @Test
  void declinesWithoutAnswersStillUseAuthenticatedActor() throws Exception {
    // 拒答不携带任何答案，但仍记录当前用户 ID。
    when(interactionService.submitInput(any(), any()))
        .thenReturn(
            new ToolInputAcceptance(
                THREAD,
                INVOCATION,
                new ToolInputReceipt(SUBMISSION, ACTOR, Instant.parse("2026-03-01T10:00:00Z")),
                true));

    mvc.perform(
            post(
                    "/api/harness/threads/{threadId}/tool-invocations/{toolInvocationId}/input",
                    THREAD,
                    INVOCATION)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"type":"DECLINE","submissionId":"%s","controlId":"%s"}
                    """
                        .formatted(SUBMISSION, TURN))
                .requestAttr(
                    StudioBrowserSession.PRINCIPAL_ATTRIBUTE,
                    new StudioPrincipal(ACTOR, StudioRole.USER)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.actorId").value(ACTOR.toString()))
        .andExpect(jsonPath("$.materialized").value(true));

    ArgumentCaptor<TurnToolInputSubmissionCommand> captor =
        ArgumentCaptor.forClass(TurnToolInputSubmissionCommand.class);
    verify(interactionService)
        .submitInput(eq(new StudioPrincipal(ACTOR, StudioRole.USER)), captor.capture());
    TurnToolInputSubmissionCommand command = captor.getValue();
    assertTrue(command.declined());
    assertEquals(List.of(), command.answers());
    assertEquals(ACTOR, command.actorId());
  }

  @Test
  void localQuestionExposesControlIdAndRunIdWithoutLegacyTurnId() throws Exception {
    UUID runId = new UUID(0L, 104);
    var page = new InteractionPageDTO();
    page.setItems(
        List.of(
            new InteractionDTO.LocalQuestion(
                "question-1",
                THREAD.toString(),
                "session-1",
                THREAD.toString(),
                "workspace-1",
                TURN.toString(),
                runId.toString(),
                "q-1",
                InteractionDTO.LocalQuestion.AnswerStatus.UNANSWERED,
                null,
                "{}",
                Instant.parse("2026-03-01T10:00:00Z"))));
    when(queryService.listInteractions(PRINCIPAL, null, null, 50)).thenReturn(page);

    mvc.perform(get("/api/harness/interactions"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].type").value("LOCAL_QUESTION"))
        .andExpect(jsonPath("$.items[0].controlId").value(TURN.toString()))
        .andExpect(jsonPath("$.items[0].runId").value(runId.toString()))
        .andExpect(jsonPath("$.items[0].turnId").doesNotExist());
  }
}
