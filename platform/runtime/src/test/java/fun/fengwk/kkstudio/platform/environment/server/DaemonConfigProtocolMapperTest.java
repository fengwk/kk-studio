package fun.fengwk.kkstudio.platform.environment.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.daemon.protocol.DaemonConfiguration;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;

import java.util.List;

/**
 * MCP fields are projected to transport-specific protocol variants; only internal config carries
 * secrets.
 */
class DaemonConfigProtocolMapperTest {

  @Test
  void projectsLocalAgentSessionLimit() {
    DaemonConfigDTO config =
        DaemonConfigCodec.read(
            "{\"studioUrl\":\"https://studio.example\","
                + "\"localAgent\":{\"maxConcurrentSessions\":12}}");

    DaemonConfiguration protocol = DaemonConfigProtocolMapper.toProtocol(config);
    assertEquals(12, protocol.getLocalAgent().getMaxConcurrentSessions());
  }

  @Test
  void projectsMcpTransportsAndOnlyProjectsSecretsFromInternalConfiguration() {
    DaemonConfigDTO config =
        DaemonConfigCodec.read(
            "{\"studioUrl\":\"https://studio.example\","
                + "\"mcpServers\":{"
                + "\"search\":{\"type\":\"stdio\",\"command\":\"mcp-search\","
                + "\"args\":[\"--stdio\"],\"env\":{\"TOKEN\":\"private-env\"}},"
                + "\"api\":{\"type\":\"http\",\"url\":\"https://mcp.example/api\","
                + "\"headers\":{\"Authorization\":\"private-header\"}}}}");

    DaemonConfiguration protocol = DaemonConfigProtocolMapper.toProtocol(config);
    assertEquals(2, protocol.getMcpServersCount());
    var http = protocol.getMcpServers(0);
    var stdio = protocol.getMcpServers(1);
    assertEquals("api", http.getId());
    assertEquals("search", stdio.getId());
    assertEquals(List.of("mcp-search", "--stdio"), stdio.getStdio().getCommandList());
    assertEquals("private-env", stdio.getStdio().getEnvMap().get("TOKEN"));
    assertEquals("https://mcp.example/api", http.getHttp().getUrl());
    assertEquals("private-header", http.getHttp().getHeadersMap().get("Authorization"));

    DaemonConfiguration publicProtocol =
        DaemonConfigProtocolMapper.toProtocol(DaemonConfigCodec.redact(config));
    assertFalse(publicProtocol.getMcpServers(0).getHttp().containsHeaders("Authorization"));
    assertFalse(publicProtocol.getMcpServers(1).getStdio().containsEnv("TOKEN"));
  }
}
