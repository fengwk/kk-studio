package fun.fengwk.kkstudio.platform.harness.http;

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
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.harness.builtin.query.ProviderRequestPreviewService;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelRequestDebugRequestDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessProviderRequestPreviewDTO;
import fun.fengwk.kkstudio.platform.orchestration.HarnessVisibility;

import java.time.Instant;
import java.util.UUID;

/** 历史 Provider 请求预览端点：路径绑定、成功投影与领域冲突的直通。 */
class HarnessProviderRequestControllerTest {

  private static final UUID SESSION_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID ENTRY_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");

  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(
          UUID.fromString("33333333-3333-3333-3333-333333333333"), "alice", StudioRole.USER);

  private final ProviderRequestPreviewService service = mock(ProviderRequestPreviewService.class);
  private final HarnessVisibility visibility = mock(HarnessVisibility.class);
  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(new HarnessProviderRequestController(service, visibility))
          .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
          .defaultRequest(get("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, PRINCIPAL))
          .build();

  @Test
  void bothPreviewEndpointsDeclareShortRepeatableReadOnlyTransactions() throws Exception {
    Transactional providerTransaction =
        HarnessProviderRequestController.class
            .getMethod("getProviderRequest", UUID.class, UUID.class, StudioPrincipal.class)
            .getAnnotation(Transactional.class);
    Transactional debugTransaction =
        HarnessModelRequestDebugController.class
            .getMethod(
                "previewModelRequest",
                UUID.class,
                HarnessModelRequestDebugRequestDTO.class,
                StudioPrincipal.class)
            .getAnnotation(Transactional.class);

    assertNotNull(providerTransaction);
    assertNotNull(debugTransaction);
    assertEquals(Isolation.REPEATABLE_READ, providerTransaction.isolation());
    assertEquals(Isolation.REPEATABLE_READ, debugTransaction.isolation());
    assertTrue(providerTransaction.readOnly());
    assertTrue(debugTransaction.readOnly());
  }

  @Test
  void mapsSessionAndEntryPathToHistoricalPreview() throws Exception {
    HarnessProviderRequestPreviewDTO preview = new HarnessProviderRequestPreviewDTO();
    preview.setRecordedAt(Instant.ofEpochMilli(1_700_000_000_000L));
    preview.setModelName("gpt-5");
    preview.setHistorySummary(
        JsonValues.readTree("{\"messages\":[{\"role\":\"USER\",\"contentCount\":1}]}"));
    preview.setSourceHeadEntryId(ENTRY_ID.toString());
    when(service.previewHistorical(PRINCIPAL.userId(), SESSION_ID, ENTRY_ID)).thenReturn(preview);

    mvc.perform(
            get(
                "/api/harness/builtin/sessions/{sessionId}/entries/{entryId}/provider-request",
                SESSION_ID,
                ENTRY_ID))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.recordedAt").exists())
        .andExpect(jsonPath("$.modelName").value("gpt-5"))
        .andExpect(jsonPath("$.historySummary.messages[0].role").value("USER"))
        .andExpect(jsonPath("$.historySummary.messages[0].contentCount").value(1))
        .andExpect(jsonPath("$.sourceHeadEntryId").value(ENTRY_ID.toString()))
        .andExpect(jsonPath("$.kind").doesNotExist())
        .andExpect(jsonPath("$.providerType").doesNotExist())
        .andExpect(jsonPath("$.bodyByteSize").doesNotExist())
        .andExpect(jsonPath("$.bodyJson").doesNotExist())
        .andExpect(jsonPath("$.notice").doesNotExist())
        .andExpect(jsonPath("$.generatedAt").doesNotExist());

    verify(visibility).requireSession(PRINCIPAL, SESSION_ID);
    verify(service).previewHistorical(PRINCIPAL.userId(), SESSION_ID, ENTRY_ID);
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
}
