package fun.fengwk.kkstudio.platform.environment;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.environment.dto.McpSecretUpdateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerConfigDTO;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.util.Map;

class McpServerServiceTest {
  @Test
  void renameKeepsPrivateHeadersButNeverReturnsThem() {
    var config = new McpServerConfigDTO();
    config.setType("http");
    config.setUrl("https://example.org/mcp");
    var patch = new McpSecretUpdateDTO();
    patch.setHeaders(
        Map.of("Authorization", new SecretUpdate(SecretUpdate.Operation.SET, "private-header")));
    var created = McpServerService.configure("search", config, patch, null);
    var renamed = McpServerService.configure("other", config, null, created);
    assertEquals("private-header", renamed.getHeaders().get("Authorization"));
    var view = McpServerService.view(1L, "other", renamed, 2L);
    assertEquals(Map.of("headers.Authorization", true), view.secretConfigured());
    assertFalse(JsonMapper.builder().build().writeValueAsString(view).contains("private-header"));
    patch.setHeaders(Map.of("Authorization", SecretUpdate.clear()));
    assertNull(McpServerService.configure("other", config, patch, renamed).getHeaders());
    assertThrows(
        DomainException.class, () -> McpServerService.configure("other", config, patch, null));
    assertThrows(
        DomainException.class, () -> McpServerService.configure("bad name", config, null, null));
    config.setCommand("bad");
    assertThrows(
        DomainException.class, () -> McpServerService.configure("other", config, null, null));
  }
}
