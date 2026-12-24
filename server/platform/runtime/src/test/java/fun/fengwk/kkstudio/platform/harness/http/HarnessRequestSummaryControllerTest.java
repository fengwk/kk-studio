package fun.fengwk.kkstudio.platform.harness.http;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.builtin.query.RequestSummaryService;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessProviderRequestPreviewDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessRequestSummaryDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessRequestSummaryMessageDTO;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 请求摘要端点：路径绑定、精确响应投影与领域冲突的直通。 */
class HarnessRequestSummaryControllerTest {

  private static final UUID THREAD_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID SESSION_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
  private static final UUID ENTRY_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");

  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(
          UUID.fromString("44444444-4444-4444-4444-444444444444"), "alice", StudioRole.USER);

  private final RequestSummaryService service = mock(RequestSummaryService.class);
  private final HarnessVisibility visibility = mock(HarnessVisibility.class);
  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(new HarnessRequestSummaryController(service, visibility))
          .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
          .defaultRequest(get("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, PRINCIPAL))
          .build();

  @Test
  void bothSummaryEndpointsDeclareShortRepeatableReadOnlyTransactions() throws Exception {
    Transactional threadTransaction =
        HarnessRequestSummaryController.class
            .getMethod("getThreadRequestSummary", UUID.class, StudioPrincipal.class)
            .getAnnotation(Transactional.class);
    Transactional providerTransaction =
        HarnessRequestSummaryController.class
            .getMethod("getProviderRequest", UUID.class, UUID.class, StudioPrincipal.class)
            .getAnnotation(Transactional.class);

    assertNotNull(threadTransaction);
    assertNotNull(providerTransaction);
    assertEquals(Isolation.REPEATABLE_READ, threadTransaction.isolation());
    assertEquals(Isolation.REPEATABLE_READ, providerTransaction.isolation());
    assertTrue(threadTransaction.readOnly());
    assertTrue(providerTransaction.readOnly());
  }

  @Test
  void mapsThreadPathToExactRequestSummary() throws Exception {
    HarnessRequestSummaryDTO summary = new HarnessRequestSummaryDTO();
    summary.setMessages(List.of(message("USER", 1), message("ASSISTANT", 2)));
    when(service.getThreadRequestSummary(PRINCIPAL.userId(), THREAD_ID)).thenReturn(summary);

    mvc.perform(get("/api/harness/builtin/threads/{threadId}/request-summary", THREAD_ID))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$", aMapWithSize(1)))
        .andExpect(jsonPath("$.messages", hasSize(2)))
        .andExpect(jsonPath("$.messages[0]", aMapWithSize(2)))
        .andExpect(jsonPath("$.messages[0].role").value("USER"))
        .andExpect(jsonPath("$.messages[0].contentCount").value(1))
        .andExpect(jsonPath("$.messages[1].role").value("ASSISTANT"))
        .andExpect(jsonPath("$.messages[1].contentCount").value(2));

    verify(visibility).requireThread(PRINCIPAL, THREAD_ID);
    verify(service).getThreadRequestSummary(PRINCIPAL.userId(), THREAD_ID);
  }

  @Test
  void threadSummarySerializesExplicitNullMessages() throws Exception {
    HarnessRequestSummaryDTO summary = new HarnessRequestSummaryDTO();
    when(service.getThreadRequestSummary(PRINCIPAL.userId(), THREAD_ID)).thenReturn(summary);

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
    when(service.previewHistorical(PRINCIPAL.userId(), SESSION_ID, ENTRY_ID)).thenReturn(preview);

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

    verify(visibility).requireSession(PRINCIPAL, SESSION_ID);
    verify(service).previewHistorical(PRINCIPAL.userId(), SESSION_ID, ENTRY_ID);
  }

  @Test
  void rejectsThreadBeforeSummaryWhenAccessFails() throws Exception {
    doThrow(HarnessVisibility.notFound()).when(visibility).requireThread(PRINCIPAL, THREAD_ID);

    ServletException failure =
        assertThrows(
            ServletException.class,
            () ->
                mvc.perform(
                    get("/api/harness/builtin/threads/{threadId}/request-summary", THREAD_ID)));

    assertInstanceOf(DomainException.class, failure.getCause());
    verify(visibility).requireThread(PRINCIPAL, THREAD_ID);
    verify(service, never()).getThreadRequestSummary(PRINCIPAL.userId(), THREAD_ID);
  }

  @Test
  void rejectsSessionBeforePreviewWhenAccessFails() throws Exception {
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
    verify(service, never()).previewHistorical(PRINCIPAL.userId(), SESSION_ID, ENTRY_ID);
  }

  @Test
  void domainConflictPassesThroughWithoutHttpBoundaryTranslation() {
    DomainException conflict = DomainException.conflict("PREVIEW_UNSUPPORTED", "unsupported");
    when(service.previewHistorical(PRINCIPAL.userId(), SESSION_ID, ENTRY_ID)).thenThrow(conflict);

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
