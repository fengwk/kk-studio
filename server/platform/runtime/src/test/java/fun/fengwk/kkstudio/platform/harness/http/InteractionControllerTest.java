package fun.fengwk.kkstudio.platform.harness.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.ToolInputAcceptance;
import fun.fengwk.kkstudio.harness.api.TurnToolInputSubmissionCommand;
import fun.fengwk.kkstudio.harness.api.tool.ToolInputReceipt;
import fun.fengwk.kkstudio.harness.runtime.input.HumanInputAnswers;
import fun.fengwk.kkstudio.harness.runtime.input.HumanInputQuestion;
import fun.fengwk.kkstudio.harness.runtime.input.HumanInputQuestionnaire;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionPageDTO;
import fun.fengwk.kkstudio.platform.interaction.InteractionQueryService;
import fun.fengwk.kkstudio.platform.interaction.InteractionService;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** 待处理交互列表与工具调用输入路由的形状。 */
class InteractionControllerTest {

  private static final Long THREAD = 101L;
  private static final Long INVOCATION = 100L;
  private static final Long ACTOR = 1L;
  private static final StudioPrincipal PRINCIPAL = new StudioPrincipal(ACTOR, StudioRole.USER);
  private static final UUID SUBMISSION = new UUID(0L, 102);
  private static final Long TURN = 103L;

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
                "201",
                THREAD.toString(),
                "202",
                "call-1",
                "ask_user",
                "{\"questions\":[]}",
                Instant.parse("2026-03-01T10:00:00Z")),
            new InteractionDTO.EnvironmentWait(
                THREAD.toString(), "202", "203", "dev", 2, Instant.parse("2026-03-01T10:00:01Z"))));
    when(queryService.listInteractions(PRINCIPAL, null, null, 50)).thenReturn(page);

    mvc.perform(get("/api/harness/interactions"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].type").value("INPUT"))
        .andExpect(jsonPath("$.items[0].toolInvocationId").value(INVOCATION.toString()))
        .andExpect(jsonPath("$.items[0].threadId").value(THREAD.toString()))
        .andExpect(jsonPath("$.items[0].spaceId").value("202"))
        .andExpect(jsonPath("$.items[0].source").doesNotExist())
        .andExpect(jsonPath("$.items[0].owner").doesNotExist())
        .andExpect(jsonPath("$.items[0].argumentsJson").value("{\"questions\":[]}"))
        .andExpect(jsonPath("$.items[0].createdAt").hasJsonPath())
        .andExpect(jsonPath("$.items[0].waitingCount").doesNotExist())
        .andExpect(jsonPath("$.items[1].type").value("ENVIRONMENT_WAIT"))
        .andExpect(jsonPath("$.items[1].environmentId").value("203"))
        .andExpect(jsonPath("$.items[1].waitingCount").value(2))
        .andExpect(jsonPath("$.items[1].toolInvocationId").doesNotExist());

    verify(queryService).listInteractions(PRINCIPAL, null, null, 50);
  }

  @Test
  void passesRootCursorAndLimitAsTypedParameters() throws Exception {
    Long root = 7L;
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
  void rejectsMalformedQueryValuesBeforeTheService() throws Exception {
    // Standalone MVC has no web ProblemAdvice. Verify the domain validation it maps to HTTP 400.
    var failure =
        assertThrows(
            ServletException.class,
            () -> mvc.perform(get("/api/harness/interactions").param("rootThreadId", "0101")));
    var validation = assertInstanceOf(DomainException.class, failure.getCause());
    assertEquals(DomainErrorCode.VALIDATION, validation.code());
    assertEquals("request", validation.resource());
    assertTrue(validation.getMessage().startsWith("rootThreadId "), validation.getMessage());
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
  void answerSlotsAreValidatedAgainstFrozenQuestions() {
    var questionnaire =
        new HumanInputQuestionnaire(
            List.of(
                new HumanInputQuestion("first", false, List.of()),
                new HumanInputQuestion("second", false, List.of())));
    when(interactionService.submitInput(eq(PRINCIPAL), any()))
        .thenAnswer(
            call -> {
              TurnToolInputSubmissionCommand command = call.getArgument(1);
              assertEquals(Arrays.asList(null, List.of("later")), command.answers());
              HumanInputAnswers.accept(questionnaire, command.declined(), command.answers());
              throw new AssertionError("missing answer accepted");
            });
    var failure =
        assertThrows(ServletException.class, () -> submitAnswer(",\"answers\":[null,[\"later\"]]"));
    var invalid = assertInstanceOf(IllegalArgumentException.class, failure.getCause());
    assertEquals("question#0 requires an answer", invalid.getMessage());
    verify(interactionService).submitInput(eq(PRINCIPAL), any());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", ",\"answers\":[null,[null]]", ",\"answers\":[[\"first\",null]]"})
  void missingAnswersOrNullOptionsAreRejectedBeforeSubmission(String answersField) {
    var failure = assertThrows(ServletException.class, () -> submitAnswer(answersField));
    var invalid = assertInstanceOf(DomainException.class, failure.getCause());
    assertEquals(DomainErrorCode.VALIDATION, invalid.code());
    verifyNoInteractions(interactionService);
  }

  private void submitAnswer(String answersField) throws Exception {
    mvc.perform(
        post(
                "/api/harness/threads/{threadId}/tool-invocations/{toolInvocationId}/input",
                THREAD,
                INVOCATION)
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                """
                {"type":"ANSWER","submissionId":"%s","controlId":"%s","questionId":"%s"%s}
                """
                    .formatted(SUBMISSION, TURN, INVOCATION, answersField)));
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
    Long runId = 104L;
    var page = new InteractionPageDTO();
    page.setItems(
        List.of(
            new InteractionDTO.LocalQuestion(
                "question-1",
                THREAD.toString(),
                "201",
                THREAD.toString(),
                "202",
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
