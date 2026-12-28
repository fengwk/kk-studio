package fun.fengwk.kkstudio.web.chatspace;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.format.support.DefaultFormattingConversionService;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import fun.fengwk.kkstudio.chatspace.ChatSpaceScheduleDispatcher;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSchedules;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDraftDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSchedulePatchDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleRunDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleRunPageDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleTargetDTO;
import fun.fengwk.kkstudio.chatspace.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.chatspace.http.ChatSpaceScheduleController;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleRunOutcome;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTargetType;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTriggerFrequency;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTriggerType;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.web.HttpBoundaryConfiguration;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

class ChatSpaceScheduleControllerTest {
  private static final UUID ACTOR_ID = UUID.fromString("10000000-0000-0000-0000-000000000001");
  private static final UUID SPACE_ID = UUID.fromString("20000000-0000-0000-0000-000000000002");
  private static final UUID SCHEDULE_ID = UUID.fromString("30000000-0000-0000-0000-000000000003");
  private static final UUID AGENT_ID = UUID.fromString("40000000-0000-0000-0000-000000000004");
  private static final UUID ENVIRONMENT_ID =
      UUID.fromString("70000000-0000-0000-0000-000000000007");
  private static final UUID KEY = UUID.fromString("50000000-0000-0000-0000-000000000005");
  private static final Instant DUE = Instant.parse("2030-01-01T09:00:00Z");

  private final ChatSpaceSchedules schedules = mock(ChatSpaceSchedules.class);
  private final ChatSpaceScheduleDispatcher dispatcher = mock(ChatSpaceScheduleDispatcher.class);
  private final StudioPrincipal actor = new StudioPrincipal(ACTOR_ID, StudioRole.USER);
  private final ChatSpaceScheduleDTO schedule =
      new ChatSpaceScheduleDTO(
          SCHEDULE_ID,
          SPACE_ID,
          "Morning",
          "Check in",
          true,
          dailyTrigger(),
          "UTC",
          ACTOR_ID,
          AGENT_ID,
          new ChatSpaceScheduleTargetDTO(
              ScheduleTargetType.NEW_SESSION,
              null,
              null,
              ENVIRONMENT_ID,
              "/schedule-work",
              WorkspaceMode.EXISTING),
          DUE,
          7);
  private MockMvc mvc;

  @BeforeEach
  void setUp() {
    when(schedules.list(ACTOR_ID, SPACE_ID)).thenReturn(List.of(schedule));
    when(schedules.create(ACTOR_ID, SPACE_ID, KEY, draft())).thenReturn(schedule);
    when(schedules.patch(ACTOR_ID, SPACE_ID, SCHEDULE_ID, patchRequest())).thenReturn(schedule);
    when(schedules.runs(ACTOR_ID, SPACE_ID, SCHEDULE_ID, "cursor-1"))
        .thenReturn(new ChatSpaceScheduleRunPageDTO(List.of(run()), "cursor-2"));
    when(schedules.runs(ACTOR_ID, SPACE_ID, SCHEDULE_ID, null))
        .thenReturn(new ChatSpaceScheduleRunPageDTO(List.of(run()), null));
    when(dispatcher.run(ACTOR_ID, SPACE_ID, SCHEDULE_ID, KEY)).thenReturn(run());

    // Use the web module's real principal resolver, strict request mapper and ProblemAdvice.
    var configuration = new HttpBoundaryConfiguration(StrictHttpJsonMapperTestSupport.get());
    var conversionService = new DefaultFormattingConversionService();
    configuration.addFormatters(conversionService);
    mvc =
        MockMvcBuilders.standaloneSetup(new ChatSpaceScheduleController(schedules, dispatcher))
            .setMessageConverters(StrictHttpJsonMapperTestSupport.httpMessageConverter())
            .setConversionService(conversionService)
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .setControllerAdvice(
                new HttpBoundaryConfiguration.CanonicalUuidBinding(),
                new ProblemAdvice(new MessageService()))
            .defaultRequest(get("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, actor))
            .build();
  }

  @Test
  void listReturnsSchedules() throws Exception {
    mvc.perform(get(path("")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(SCHEDULE_ID.toString()))
        .andExpect(jsonPath("$[0].version").value(7))
        .andExpect(jsonPath("$[0].target.workspaceMode").value("EXISTING"));

    verify(schedules).list(ACTOR_ID, SPACE_ID);
  }

  /** Covers mutation routes, including UUID idempotency keys and the canonical version token. */
  @Test
  void createPatchDeleteAndRunForwardIdempotencyAndVersionInputs() throws Exception {
    mvc.perform(
            post(path(""))
                .header("Idempotency-Key", KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createBody()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").value(SCHEDULE_ID.toString()));

    mvc.perform(
            patch(path("/" + SCHEDULE_ID))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"expectedVersion":"7","enabled":false}
                    """))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(7));

    mvc.perform(delete(path("/" + SCHEDULE_ID)).param("expectedVersion", "7"))
        .andExpect(status().isOk());

    mvc.perform(post(path("/" + SCHEDULE_ID + "/runs")).header("Idempotency-Key", KEY))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.result").value("SUBMITTED"));

    verify(schedules).create(ACTOR_ID, SPACE_ID, KEY, draft());
    verify(schedules).patch(ACTOR_ID, SPACE_ID, SCHEDULE_ID, patchRequest());
    verify(schedules).delete(ACTOR_ID, SPACE_ID, SCHEDULE_ID, 7L);
    verify(dispatcher).run(ACTOR_ID, SPACE_ID, SCHEDULE_ID, KEY);
  }

  /** Confirms the runs endpoint forwards a cursor when present and null when omitted. */
  @Test
  void runsAcceptAnOptionalBeforeCursor() throws Exception {
    mvc.perform(get(path("/" + SCHEDULE_ID + "/runs")).param("before", "cursor-1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].id").value(run().id().toString()))
        .andExpect(jsonPath("$.olderCursor").value("cursor-2"));

    mvc.perform(get(path("/" + SCHEDULE_ID + "/runs")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.olderCursor").doesNotExist());

    verify(schedules).runs(ACTOR_ID, SPACE_ID, SCHEDULE_ID, "cursor-1");
    verify(schedules).runs(ACTOR_ID, SPACE_ID, SCHEDULE_ID, null);
  }

  /** Invalid controller inputs and missing required values use the production ProblemAdvice. */
  @Test
  void invalidInputsReturnProblemJsonFromTheHttpBoundary() throws Exception {
    assertValidationProblem(
        post(path(""))
            .header("Idempotency-Key", "not-a-uuid")
            .contentType(MediaType.APPLICATION_JSON)
            .content(createBody()),
        "INVALID_ARGUMENT");
    assertValidationProblem(post(path("/" + SCHEDULE_ID + "/runs")), null);
    assertValidationProblem(delete(path("/" + SCHEDULE_ID)), null);
    assertValidationProblem(
        delete(path("/" + SCHEDULE_ID)).param("expectedVersion", "01"), "INVALID_ARGUMENT");
    assertValidationProblem(
        post(path(""))
            .header("Idempotency-Key", KEY)
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                createBody()
                    .replace("\"workspaceMode\": \"EXISTING\"", "\"workspaceMode\": \"REMOTE\"")),
        null);
    assertValidationProblem(
        post(path("/" + SCHEDULE_ID + "/runs")).header("Idempotency-Key", "not-a-uuid"),
        "INVALID_ARGUMENT");
  }

  /** Business conflicts preserve their reason or version metadata across the HTTP boundary. */
  @Test
  void scheduleConflictsReturnProblemJsonWithConflictDetails() throws Exception {
    when(schedules.create(ACTOR_ID, SPACE_ID, KEY, draft()))
        .thenThrow(DomainException.conflict("IDEMPOTENCY_KEY_REUSED", "Key was already used"));
    mvc.perform(
            post(path(""))
                .header("Idempotency-Key", KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createBody()))
        .andExpect(status().isConflict())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.code").value("conflict"))
        .andExpect(jsonPath("$.reason").value("IDEMPOTENCY_KEY_REUSED"));

    doThrow(DomainException.versionConflict("schedule", 7L, 9L))
        .when(schedules)
        .delete(ACTOR_ID, SPACE_ID, SCHEDULE_ID, 7L);
    mvc.perform(delete(path("/" + SCHEDULE_ID)).param("expectedVersion", "7"))
        .andExpect(status().isConflict())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.code").value("version_conflict"))
        .andExpect(jsonPath("$.errors.expectedVersion").value(7))
        .andExpect(jsonPath("$.errors.actualVersion").value(9));
  }

  private void assertValidationProblem(MockHttpServletRequestBuilder request, String reason)
      throws Exception {
    var result =
        mvc.perform(request)
            .andExpect(status().isBadRequest())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.status").value(400))
            .andExpect(jsonPath("$.code").value("validation"));
    if (reason != null) {
      result.andExpect(jsonPath("$.reason").value(reason));
    }
  }

  private static String path(String suffix) {
    return "/api/chat-spaces/" + SPACE_ID + "/schedules" + suffix;
  }

  private static ChatSpaceScheduleDraftDTO draft() {
    // HTTP 绑定层不应用默认值：缺省的 catchUpMinutes 以 null 交给服务在接纳时处理。
    return new ChatSpaceScheduleDraftDTO(
        "Morning",
        "Check in",
        true,
        new ScheduleTriggerDTO(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.DAILY,
            null,
            "09:00",
            null,
            null,
            null,
            null),
        "UTC",
        AGENT_ID,
        new ChatSpaceScheduleTargetDTO(
            ScheduleTargetType.NEW_SESSION,
            null,
            null,
            ENVIRONMENT_ID,
            "/schedule-work",
            WorkspaceMode.EXISTING));
  }

  private static String createBody() {
    return """
        {
          "title": "Morning",
          "message": "Check in",
          "enabled": true,
          "trigger": {"type": "REPEAT", "frequency": "DAILY", "time": "09:00"},
          "timeZone": "UTC",
          "agentId": "%s",
          "target": {
            "type": "NEW_SESSION",
            "workspaceMode": "EXISTING",
            "environmentId": "%s",
            "cwd": "/schedule-work"
          }
        }
        """
        .formatted(AGENT_ID, ENVIRONMENT_ID);
  }

  private static ChatSpaceSchedulePatchDTO patchRequest() {
    return new ChatSpaceSchedulePatchDTO("7", null, null, false, null, null, null, null);
  }

  private static ScheduleTriggerDTO dailyTrigger() {
    return new ScheduleTriggerDTO(
        ScheduleTriggerType.REPEAT,
        ScheduleTriggerFrequency.DAILY,
        null,
        "09:00",
        null,
        null,
        null,
        10);
  }

  private static ChatSpaceScheduleRunDTO run() {
    return new ChatSpaceScheduleRunDTO(
        UUID.fromString("60000000-0000-0000-0000-000000000006"),
        DUE,
        DUE,
        ACTOR_ID,
        ScheduleRunOutcome.SUBMITTED,
        null,
        null);
  }
}
