package fun.fengwk.kkstudio.ide.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.gateway.ClusterEnvironmentIdeInternalDataPlaneController;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayConstants;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayDataPlane;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthenticationException;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

class ClusterEnvironmentIdeInternalDataPlaneControllerTest {

  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final UUID VIEW = UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final UUID USER_ID = UUID.fromString("77777777-7777-4777-8777-777777777777");

  @Test
  void dataHttpDispatchesAfterAuth() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    ClusterInternalAuthentication auth = mock(ClusterInternalAuthentication.class);

    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    ClusterEnvironmentIdeInternalDataPlaneController controller =
        new ClusterEnvironmentIdeInternalDataPlaneController(dataPlane, registry, auth);

    HttpServletRequest req = mock(HttpServletRequest.class);
    String path = "/internal/ide/environments/" + ENV + "/data-http";
    String rawQuery = "viewId=" + VIEW + "&path=%2Fsrc%2Fa.ts&userId=" + USER_ID;
    when(req.getMethod()).thenReturn("POST");
    when(req.getRequestURI()).thenReturn(path);
    when(req.getQueryString()).thenReturn(rawQuery);
    HttpServletResponse res = mock(HttpServletResponse.class);

    controller.dataHttp(ENV.value(), req, res);

    verify(auth).verify("POST", path + "?" + rawQuery, Map.of());
    verifyNoFormAccess(req);
    verify(req).setAttribute(IdeGatewayConstants.INTERNAL_USER_ID_ATTRIBUTE, USER_ID);
    verify(dataPlane).handleInternalDataPlane(eq(ENV), eq(VIEW), eq("/src/a.ts"), any(), eq(res));
  }

  @Test
  void dataWebSocketDispatchesAfterAuth() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    ClusterInternalAuthentication auth = mock(ClusterInternalAuthentication.class);

    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    ClusterEnvironmentIdeInternalDataPlaneController controller =
        new ClusterEnvironmentIdeInternalDataPlaneController(dataPlane, registry, auth);

    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/internal/ide/environments/" + ENV + "/data-ws");
    when(req.getQueryString()).thenReturn("viewId=" + VIEW + "&path=%2Fws&userId=" + USER_ID);
    HttpServletResponse res = mock(HttpServletResponse.class);

    controller.dataWebSocket(ENV.value(), req, res);

    verify(auth).verify(any(), any(), any());
    verify(req).setAttribute(IdeGatewayConstants.INTERNAL_USER_ID_ATTRIBUTE, USER_ID);
    verify(dataPlane).handleInternalDataPlane(eq(ENV), eq(VIEW), eq("/ws"), any(), eq(res));
  }

  /** 非 owner 抛出领域错误，由统一内部错误信封映射为 409。 */
  @Test
  void nonOwnerFailsWithIdeUnavailableBeforeForwarding() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    ClusterInternalAuthentication auth = mock(ClusterInternalAuthentication.class);

    // Route is remote (not local)
    when(registry.route(ENV))
        .thenReturn(
            Optional.of(
                ClusterOwnerRoute.remote(UUID.randomUUID(), URI.create("http://127.0.0.1:8080"))));

    ClusterEnvironmentIdeInternalDataPlaneController controller =
        new ClusterEnvironmentIdeInternalDataPlaneController(dataPlane, registry, auth);

    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getMethod()).thenReturn("GET");
    HttpServletResponse res = mock(HttpServletResponse.class);

    DomainException error =
        assertThrows(DomainException.class, () -> controller.dataHttp(ENV.value(), req, res));
    assertEquals("IDE_UNAVAILABLE", error.reason());
    verifyNoFormAccess(req);
    verifyNoInteractions(dataPlane);
  }

  /** 认证失败按认证异常上抛，由统一内部错误信封映射为 401。 */
  @Test
  void authenticationFailureFailsBeforeForwarding() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    ClusterInternalAuthentication auth = mock(ClusterInternalAuthentication.class);
    doThrow(new ClusterInternalAuthenticationException("bad signature"))
        .when(auth)
        .verify(any(), any(), any());

    ClusterEnvironmentIdeInternalDataPlaneController controller =
        new ClusterEnvironmentIdeInternalDataPlaneController(dataPlane, registry, auth);

    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getMethod()).thenReturn("POST");
    when(req.getQueryString()).thenReturn("path=%");
    HttpServletResponse res = mock(HttpServletResponse.class);

    // Even an invalid query is not parsed if authentication fails.
    assertThrows(
        ClusterInternalAuthenticationException.class,
        () -> controller.dataHttp(ENV.value(), req, res));
    verifyNoFormAccess(req);
    verifyNoInteractions(dataPlane);
    verifyNoInteractions(registry);
  }

  @Test
  void rejectsInvalidSignedQueryWithoutLookingForValuesInTheForm() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    ClusterEnvironmentIdeInternalDataPlaneController controller =
        new ClusterEnvironmentIdeInternalDataPlaneController(
            dataPlane, registry, mock(ClusterInternalAuthentication.class));
    String viewPath = "viewId=" + VIEW + "&path=%2Fnotes";
    for (String rawQuery :
        List.of(
            viewPath,
            viewPath + "&userId=" + USER_ID + "&userId=" + USER_ID,
            viewPath + "&userId=not-a-uuid",
            "viewId=" + VIEW + "&path=relative&userId=" + USER_ID,
            "viewId=" + VIEW + "&path=%&userId=" + USER_ID,
            "viewId=" + VIEW + "&path=%2F%FF&userId=" + USER_ID)) {
      HttpServletRequest req = mock(HttpServletRequest.class);
      when(req.getMethod()).thenReturn("POST");
      when(req.getQueryString()).thenReturn(rawQuery);
      HttpServletResponse res = mock(HttpServletResponse.class);
      assertThrows(
          DomainException.class, () -> controller.dataHttp(ENV.value(), req, res), rawQuery);
      verifyNoFormAccess(req);
    }
    verifyNoInteractions(dataPlane);
  }

  private static void verifyNoFormAccess(HttpServletRequest req) throws Exception {
    verify(req, never()).getParameter(any());
    verify(req, never()).getParameterValues(any());
    verify(req, never()).getParameterMap();
    verify(req, never()).getParameterNames();
    verify(req, never()).getInputStream();
    verify(req, never()).getReader();
  }
}
