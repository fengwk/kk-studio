package fun.fengwk.kkstudio.platform.pluginhost.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStatus;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthCompleteRequestDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthKindDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthPrepareDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthPrepareRequestDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthStatus;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthStatusDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConfigurationUpdateRequestDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConnectionCheckDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConnectionCheckRequestDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginDTO;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginManagementService;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** {@link PluginController} 的委托、状态码与 no-store 边界；错误映射由 web 的统一 advice 负责。 */
class PluginControllerTest {

  private static final String VALUES_JSON = "{\"enabled\":true}";
  private static final UUID OWNER_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");
  private static final StudioPrincipal OWNER = new StudioPrincipal(OWNER_ID, StudioRole.USER);

  private PluginManagementService pluginManagementService;
  private PluginController controller;

  @BeforeEach
  void setUp() {
    pluginManagementService = mock(PluginManagementService.class);
    controller = new PluginController(pluginManagementService);
  }

  @Test
  void listAndDetailReturnTheSafeProjectionDirectly() {
    PluginDTO plugin = samplePluginDTO("my-plugin");
    when(pluginManagementService.listPlugins(OWNER_ID)).thenReturn(List.of(plugin));
    when(pluginManagementService.getPlugin(OWNER_ID, "my-plugin")).thenReturn(plugin);

    ResponseEntity<List<PluginDTO>> list = controller.listPlugins(OWNER);
    assertEquals("no-store", list.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL));
    assertEquals(List.of(plugin), list.getBody());
    ResponseEntity<PluginDTO> detail = controller.getPlugin(OWNER, "my-plugin");
    assertEquals("no-store", detail.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL));
    assertSame(plugin, detail.getBody());
  }

  @Test
  void configurationUpdatePassesTheTypedRequestThrough() {
    PluginDTO applied = samplePluginDTO("my-plugin");
    when(pluginManagementService.updateConfiguration(
            OWNER_ID,
            "my-plugin",
            7L,
            VALUES_JSON,
            Map.of("apiKey", new SecretUpdate(SecretUpdate.Operation.SET, "secret")),
            true))
        .thenReturn(applied);

    PluginConfigurationUpdateRequestDTO request = new PluginConfigurationUpdateRequestDTO();
    request.setExpectedVersion(7L);
    request.setValuesJson(VALUES_JSON);
    request.setConfirmCredentialReset(true);
    request.setSecretPatch(
        Map.of("apiKey", new SecretUpdate(SecretUpdate.Operation.SET, "secret")));

    ResponseEntity<PluginDTO> response =
        controller.updateConfiguration(OWNER, "my-plugin", request);

    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertEquals("no-store", response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL));
    assertSame(applied, response.getBody());
  }

  /** 保存成功但本节点尚未应用时必须以 202 表达，而不是当作已生效。 */
  @Test
  void pendingApplicationIsReportedAsAccepted() {
    PluginDTO pending = samplePluginDTO("my-plugin");
    pending.setApplicationError("configuration is saved but this node has not applied it yet");
    when(pluginManagementService.updateConfiguration(
            OWNER_ID, "my-plugin", 7L, VALUES_JSON, null, false))
        .thenReturn(pending);

    PluginConfigurationUpdateRequestDTO request = new PluginConfigurationUpdateRequestDTO();
    request.setExpectedVersion(7L);
    request.setValuesJson(VALUES_JSON);

    ResponseEntity<PluginDTO> response =
        controller.updateConfiguration(OWNER, "my-plugin", request);

    assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
    assertEquals("no-store", response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL));
    assertSame(pending, response.getBody());
  }

  @Test
  void checkConnectionReturnsTheTypedResultWithNoStore() {
    PluginConnectionCheckDTO result = new PluginConnectionCheckDTO();
    result.setPluginId("my-plugin");
    result.setAppliedVersion(8L);
    result.setCheckedAt(Instant.parse("2026-03-01T12:00:00Z"));
    result.setReachability(PluginConnectionCheckDTO.Reachability.REACHABLE);
    result.setAuthentication(PluginConnectionCheckDTO.Authentication.ACCEPTED);
    when(pluginManagementService.checkConnection(OWNER_ID, "my-plugin", 8L)).thenReturn(result);

    PluginConnectionCheckRequestDTO request = new PluginConnectionCheckRequestDTO();
    request.setExpectedVersion(8L);
    ResponseEntity<PluginConnectionCheckDTO> response =
        controller.checkConnection(OWNER, "my-plugin", request);

    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertEquals("no-store", response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL));
    assertSame(result, response.getBody());
    verify(pluginManagementService).checkConnection(OWNER_ID, "my-plugin", 8L);
  }

  @Test
  void authPrepareAndCompleteReturnNoStoreProjections() {
    PluginAuthPrepareDTO prepared = new PluginAuthPrepareDTO();
    prepared.setAuthAttemptId("attempt-1");
    prepared.setLoginUrl("https://login.example/cn");
    when(pluginManagementService.prepareAuth(OWNER_ID, "my-plugin", "CN")).thenReturn(prepared);

    PluginAuthPrepareRequestDTO prepareRequest = new PluginAuthPrepareRequestDTO();
    prepareRequest.setRegion("CN");
    ResponseEntity<PluginAuthPrepareDTO> preparedResponse =
        controller.prepareAuth(OWNER, "my-plugin", prepareRequest);
    assertEquals(HttpStatus.OK, preparedResponse.getStatusCode());
    assertEquals("no-store", preparedResponse.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL));
    assertSame(prepared, preparedResponse.getBody());

    when(pluginManagementService.completeAuth(OWNER_ID, "my-plugin", "attempt-1", "app://callback"))
        .thenReturn(PluginAuthStatus.SUCCEEDED);
    PluginAuthCompleteRequestDTO completeRequest = new PluginAuthCompleteRequestDTO();
    completeRequest.setAuthAttemptId("attempt-1");
    completeRequest.setCallbackUrl("app://callback");
    ResponseEntity<PluginAuthStatusDTO> completedResponse =
        controller.completeAuth(OWNER, "my-plugin", completeRequest);
    assertEquals(HttpStatus.OK, completedResponse.getStatusCode());
    assertEquals("no-store", completedResponse.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL));
    assertEquals(new PluginAuthStatusDTO(PluginAuthStatus.SUCCEEDED), completedResponse.getBody());
  }

  @Test
  void disconnectIsIdempotentAndReturnsNoContent() {
    ResponseEntity<Void> response = controller.disconnect(OWNER, "my-plugin");

    assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode());
    assertNull(response.getBody());
    verify(pluginManagementService).disconnect(OWNER_ID, "my-plugin");
  }

  private static PluginDTO samplePluginDTO(String pluginId) {
    PluginDTO dto = new PluginDTO();
    dto.setPluginId(pluginId);
    dto.setName("Test Plugin");
    dto.setPluginVersion("1.0.0");
    dto.setAuthKind(new PluginAuthKindDTO.Interactive(List.of("us-east-1"), false));
    dto.setStatus(PluginCredentialStatus.CONNECTED);
    dto.setRegion("us-east-1");
    return dto;
  }
}
