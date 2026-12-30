package fun.fengwk.kkstudio.platform.harness.http;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.builtin.query.RequestSummaryService;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessProviderRequestPreviewDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessRequestSummaryDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessRequestSummaryMessageDTO;

import java.time.Instant;
import java.util.List;

/** 请求摘要端点：路径绑定、精确响应投影与领域冲突的直通。 */
class HarnessRequestSummaryControllerTest {

  private static final Long THREAD_ID = 1118481L;
  private static final Long SESSION_ID = 2236962L;
  private static final Long ENTRY_ID = 3355443L;

  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(Long.valueOf(4473924L), StudioRole.USER);

  private final RequestSummaryService service = mock(RequestSummaryService.class);
  private final MockMvc mvc = mvc(service);

  private static MockMvc mvc(RequestSummaryService service) {
    return MockMvcBuilders.standaloneSetup(new HarnessRequestSummaryController(service))
        .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
        .defaultRequest(get("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, PRINCIPAL))
        .build();
  }

  @Test
  void mapsThreadPathToExactRequestSummary() throws Exception {
    HarnessRequestSummaryDTO summary = new HarnessRequestSummaryDTO();
    summary.setMessages(List.of(message("USER", 1), message("ASSISTANT", 2)));
    when(service.getThreadRequestSummary(PRINCIPAL, THREAD_ID)).thenReturn(summary);

    mvc.perform(get("/api/harness/builtin/threads/{threadId}/request-summary", THREAD_ID))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$", aMapWithSize(1)))
        .andExpect(jsonPath("$.messages", hasSize(2)))
        .andExpect(jsonPath("$.messages[0]", aMapWithSize(2)))
        .andExpect(jsonPath("$.messages[0].role").value("USER"))
        .andExpect(jsonPath("$.messages[0].contentCount").value(1))
        .andExpect(jsonPath("$.messages[1].role").value("ASSISTANT"))
        .andExpect(jsonPath("$.messages[1].contentCount").value(2));

    verify(service).getThreadRequestSummary(PRINCIPAL, THREAD_ID);
  }

  @Test
  void threadSummarySerializesExplicitNullMessages() throws Exception {
    HarnessRequestSummaryDTO summary = new HarnessRequestSummaryDTO();
    when(service.getThreadRequestSummary(PRINCIPAL, THREAD_ID)).thenReturn(summary);

    mvc.perform(get("/api/harness/builtin/threads/{threadId}/request-summary", THREAD_ID))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$", aMapWithSize(1)))
        .andExpect(jsonPath("$.messages").value(nullValue()));
  }

  @Test
  void mapsSessionAndEntryPathToHistoricalPreview() throws Exception {
    HarnessProviderRequestPreviewDTO preview = new HarnessProviderRequestPreviewDTO();
    preview.setRecordedAt(Instant.ofEpochMilli(1_700_000_000_000L));
    preview.setModelName("gpt-5");
    preview.setSourceHeadEntryId(ENTRY_ID.toString());
    preview.setMessages(List.of(message("USER", 1)));
    when(service.previewHistorical(PRINCIPAL, SESSION_ID, ENTRY_ID)).thenReturn(preview);

    mvc.perform(
            get(
                "/api/harness/builtin/sessions/{sessionId}/entries/{entryId}/provider-request",
                SESSION_ID,
                ENTRY_ID))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$", aMapWithSize(4)))
        .andExpect(jsonPath("$.recordedAt").exists())
        .andExpect(jsonPath("$.modelName").value("gpt-5"))
        .andExpect(jsonPath("$.sourceHeadEntryId").value(ENTRY_ID.toString()))
        .andExpect(jsonPath("$.messages", hasSize(1)))
        .andExpect(jsonPath("$.messages[0]", aMapWithSize(2)))
        .andExpect(jsonPath("$.messages[0].role").value("USER"))
        .andExpect(jsonPath("$.messages[0].contentCount").value(1));

    verify(service).previewHistorical(PRINCIPAL, SESSION_ID, ENTRY_ID);
  }

  @Test
  void rejectsThreadBeforeSummaryWhenAccessFails() {
    var runtime = mock(HarnessRuntime.class);
    var models = mock(ModelRepository.class);
    var visibility = mock(HarnessVisibility.class);
    var mvc = mvc(new RequestSummaryService(runtime, models, visibility));
    doThrow(HarnessVisibility.notFound()).when(visibility).requireThread(PRINCIPAL, THREAD_ID);

    ServletException failure =
        assertThrows(
            ServletException.class,
            () ->
                mvc.perform(
                    get("/api/harness/builtin/threads/{threadId}/request-summary", THREAD_ID)));

    assertInstanceOf(DomainException.class, failure.getCause());
    verify(visibility).requireThread(PRINCIPAL, THREAD_ID);
    verifyNoInteractions(runtime, models);
  }

  @Test
  void rejectsSessionBeforePreviewWhenAccessFails() {
    var runtime = mock(HarnessRuntime.class);
    var models = mock(ModelRepository.class);
    var visibility = mock(HarnessVisibility.class);
    var mvc = mvc(new RequestSummaryService(runtime, models, visibility));
    doThrow(HarnessVisibility.notFound()).when(visibility).requireSession(PRINCIPAL, SESSION_ID);

    ServletException failure =
        assertThrows(
            ServletException.class,
            () ->
                mvc.perform(
                    get(
                        "/api/harness/builtin/sessions/{sessionId}/entries/{entryId}/provider-request",
                        SESSION_ID,
                        ENTRY_ID)));

    assertInstanceOf(DomainException.class, failure.getCause());
    verify(visibility).requireSession(PRINCIPAL, SESSION_ID);
    verifyNoInteractions(runtime, models);
  }

  @Test
  void domainConflictPassesThroughWithoutHttpBoundaryTranslation() {
    DomainException conflict = DomainException.conflict("PREVIEW_UNSUPPORTED", "unsupported");
    when(service.previewHistorical(PRINCIPAL, SESSION_ID, ENTRY_ID)).thenThrow(conflict);

    ServletException failure =
        assertThrows(
            ServletException.class,
            () ->
                mvc.perform(
                    get(
                        "/api/harness/builtin/sessions/{sessionId}/entries/{entryId}/provider-request",
                        SESSION_ID,
                        ENTRY_ID)));
    DomainException error = assertInstanceOf(DomainException.class, failure.getCause());
    assertSame(conflict, error);
    assertEquals(DomainErrorCode.CONFLICT, error.code());
    assertEquals("PREVIEW_UNSUPPORTED", error.reason());
  }

  private static HarnessRequestSummaryMessageDTO message(String role, int contentCount) {
    HarnessRequestSummaryMessageDTO dto = new HarnessRequestSummaryMessageDTO();
    dto.setRole(AgentMessageRole.valueOf(role));
    dto.setContentCount(contentCount);
    return dto;
  }
}
