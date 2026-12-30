package fun.fengwk.kkstudio.web.controller;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.builtin.query.RequestSummaryService;
import fun.fengwk.kkstudio.platform.harness.http.HarnessRequestSummaryController;

/** 请求摘要的 HTTP 认证资源边界。 */
class HarnessRequestSummaryAuthorizationTest {

  private static final Long THREAD_ID = 9007199254741214L;
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(9007199254741215L, StudioRole.USER);

  private final RequestSummaryService service = mock(RequestSummaryService.class);
  private final HarnessVisibility visibility = mock(HarnessVisibility.class);
  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(new HarnessRequestSummaryController(service, visibility))
          .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
          .defaultRequest(get("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, PRINCIPAL))
          .build();

  @Test
  void deniedThreadDoesNotReachRequestSummaryService() {
    doThrow(HarnessVisibility.notFound()).when(visibility).requireThread(PRINCIPAL, THREAD_ID);

    ServletException failure =
        assertThrows(
            ServletException.class,
            () ->
                mvc.perform(
                    get("/api/harness/builtin/threads/{threadId}/request-summary", THREAD_ID)));

    assertInstanceOf(DomainException.class, failure.getCause());
    verify(visibility).requireThread(PRINCIPAL, THREAD_ID);
    verifyNoInteractions(service);
  }
}
