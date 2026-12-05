package fun.fengwk.kkstudio.web.controller;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.harness.builtin.query.ModelRequestDebugService;
import fun.fengwk.kkstudio.platform.harness.http.HarnessModelRequestDebugController;
import fun.fengwk.kkstudio.platform.orchestration.HarnessVisibility;
import fun.fengwk.kkstudio.platform.orchestration.ResourceAccess;

import java.util.UUID;

/** Model Request Debug 的 HTTP 认证资源边界。 */
class HarnessModelRequestDebugAuthorizationTest {

  private static final UUID THREAD_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(
          UUID.fromString("22222222-2222-2222-2222-222222222222"), "alice", StudioRole.USER);

  private final ModelRequestDebugService service = mock(ModelRequestDebugService.class);
  private final HarnessVisibility visibility = mock(HarnessVisibility.class);
  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(new HarnessModelRequestDebugController(service, visibility))
          .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
          .defaultRequest(
              post("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, PRINCIPAL))
          .build();

  @Test
  void deniedThreadDoesNotReachDebugService() {
    doThrow(ResourceAccess.notFound()).when(visibility).requireThread(PRINCIPAL, THREAD_ID);

    ServletException failure =
        assertThrows(
            ServletException.class,
            () ->
                mvc.perform(
                    post("/api/harness/builtin/threads/{threadId}/model-request-debug", THREAD_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")));

    assertInstanceOf(DomainException.class, failure.getCause());
    verify(visibility).requireThread(PRINCIPAL, THREAD_ID);
    verifyNoInteractions(service);
  }
}
