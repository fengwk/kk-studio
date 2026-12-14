package fun.fengwk.kkstudio.platform.environment.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.daemon.protocol.DaemonConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalAgentConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.LspConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.McpConfiguration;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonLspConfiguration;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonLspServerConfiguration;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonMcpServerConfiguration;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Capability declarations are encoded independently of foundation settings. */
class DaemonConfigProtocolMapperTest {

  @Test
  void projectsOnlyFoundationBashAndProxySettings() {
    DaemonConfigDTO config =
        DaemonConfigCodec.read(
            "{\"bashExecutable\":\"/bin/bash\",\"proxyUrl\":\"http://127.0.0.1:7890\","
                + "\"localAgent\":{\"maxConcurrentSessions\":12}} ");

    DaemonConfiguration protocol = DaemonConfigProtocolMapper.toProtocol(config);

    assertEquals("/bin/bash", protocol.getBashExecutable());
    assertEquals("http://127.0.0.1:7890", protocol.getProxyUrl());
  }

  @Test
  void projectsLspAndLocalAgentAsCapabilityConfigs() throws Exception {
    DaemonConfigDTO config =
        DaemonConfigCodec.read(
            "{\"lsp\":{\"servers\":{\"go\":{\"command\":[\"gopls\"],"
                + "\"extensions\":[\".go\"]}}},"
                + "\"localAgent\":{\"maxConcurrentSessions\":12}}");

    var capabilityConfigs = DaemonConfigProtocolMapper.toCapabilityConfigs(config);
    LspConfiguration lsp = LspConfiguration.parseFrom(capabilityConfigs.get("lsp"));
    LocalAgentConfiguration localAgent =
        LocalAgentConfiguration.parseFrom(capabilityConfigs.get("local-agent"));

    assertEquals("go", lsp.getServers(0).getId());
    assertEquals(List.of("gopls"), lsp.getServers(0).getCommandList());
    assertEquals(12, localAgent.getMaxConcurrentSessions());
    assertTrue(DaemonConfigProtocolMapper.toProtocol(config).getAllFields().isEmpty());
  }

  @Test
  void emitsEmptyPayloadsForOmittedCapabilitiesSoAppliedConfigsCanBeCleared() throws Exception {
    DaemonConfigDTO configured =
        DaemonConfigCodec.read(
            "{\"lsp\":{\"servers\":{\"go\":{\"command\":[\"gopls\"],"
                + "\"extensions\":[\".go\"]}}},"
                + "\"localAgent\":{\"maxConcurrentSessions\":12},"
                + "\"mcpServers\":{\"api\":{\"type\":\"http\","
                + "\"url\":\"https://mcp.example/api\"}}}");
    Map<String, ByteString> current = DaemonConfigProtocolMapper.toCapabilityConfigs(configured);
    Map<String, ByteString> cleared =
        DaemonConfigProtocolMapper.toCapabilityConfigs(new DaemonConfigDTO());

    assertEquals(Set.of("lsp", "local-agent", "mcp"), cleared.keySet());
    assertEquals(current.keySet(), cleared.keySet());
    assertNotEquals(current.get("lsp"), cleared.get("lsp"));
    assertNotEquals(current.get("local-agent"), cleared.get("local-agent"));
    assertNotEquals(current.get("mcp"), cleared.get("mcp"));
    assertEquals(LspConfiguration.getDefaultInstance().toByteString(), cleared.get("lsp"));
    assertEquals(
        LocalAgentConfiguration.getDefaultInstance().toByteString(), cleared.get("local-agent"));
    assertEquals(McpConfiguration.getDefaultInstance().toByteString(), cleared.get("mcp"));
  }

  @Test
  void mapsEnabledLspAndMcpFieldsAndOmitsDisabledServers() throws Exception {
    DaemonLspServerConfiguration lspServer = new DaemonLspServerConfiguration();
    lspServer.setCommand(List.of("gopls"));
    lspServer.setEnv(Map.of("GOFLAGS", "-mod=readonly"));
    DaemonLspServerConfiguration disabledLspServer = new DaemonLspServerConfiguration();
    disabledLspServer.setEnabled(false);
    disabledLspServer.setCommand(List.of("ignored"));
    DaemonLspConfiguration lsp = new DaemonLspConfiguration();
    lsp.setServers(Map.of("go", lspServer, "disabled", disabledLspServer));

    DaemonMcpServerConfiguration stdio = new DaemonMcpServerConfiguration();
    stdio.setType("stdio");
    stdio.setCommand("mcp-search");
    stdio.setEnabled(true);
    stdio.setDescription("must not cross the protocol boundary");
    stdio.setTimeoutSeconds(60);
    stdio.setCwd("~/workspace");
    stdio.setEnv(Map.of("TOKEN", "secret"));
    stdio.setIncludeTools(List.of("search", "lookup"));
    stdio.setExcludeTools(List.of("delete"));
    DaemonMcpServerConfiguration disabledMcp = new DaemonMcpServerConfiguration();
    disabledMcp.setType("http");
    disabledMcp.setUrl("https://ignored.example/mcp");
    disabledMcp.setEnabled(false);
    DaemonConfigDTO config = new DaemonConfigDTO();
    config.setLsp(lsp);
    config.setMcpServers(Map.of("search", stdio, "disabled", disabledMcp));

    Map<String, ByteString> capabilityConfigs =
        DaemonConfigProtocolMapper.toCapabilityConfigs(config);
    LspConfiguration lspProtocol = LspConfiguration.parseFrom(capabilityConfigs.get("lsp"));
    McpConfiguration mcpProtocol = McpConfiguration.parseFrom(capabilityConfigs.get("mcp"));

    assertEquals(1, lspProtocol.getServersCount());
    assertEquals("go", lspProtocol.getServers(0).getId());
    assertEquals("-mod=readonly", lspProtocol.getServers(0).getEnvMap().get("GOFLAGS"));
    assertEquals(1, mcpProtocol.getServersCount());
    var stdioProtocol = mcpProtocol.getServers(0);
    assertEquals(60, stdioProtocol.getTimeoutSeconds());
    assertEquals(List.of("search", "lookup"), stdioProtocol.getIncludeToolsList());
    assertEquals(List.of("delete"), stdioProtocol.getExcludeToolsList());
    assertEquals("~/workspace", stdioProtocol.getStdio().getCwd());
    assertEquals("secret", stdioProtocol.getStdio().getEnvMap().get("TOKEN"));
    assertFalse(stdioProtocol.toString().contains("must not cross the protocol boundary"));
  }

  @Test
  void projectsMcpTransportsAndOnlyProjectsSecretsFromInternalConfiguration() throws Exception {
    DaemonConfigDTO config =
        DaemonConfigCodec.read(
            "{"
                + "\"mcpServers\":{"
                + "\"search\":{\"type\":\"stdio\",\"command\":\"mcp-search\","
                + "\"args\":[\"--stdio\"],\"env\":{\"TOKEN\":\"private-env\"}},"
                + "\"api\":{\"type\":\"http\",\"url\":\"https://mcp.example/api\","
                + "\"headers\":{\"Authorization\":\"private-header\"}}}}");

    McpConfiguration protocol =
        McpConfiguration.parseFrom(
            DaemonConfigProtocolMapper.toCapabilityConfigs(config).get("mcp"));
    assertEquals(2, protocol.getServersCount());
    var http = protocol.getServers(0);
    var stdio = protocol.getServers(1);
    assertEquals("api", http.getId());
    assertEquals("search", stdio.getId());
    assertEquals(List.of("mcp-search", "--stdio"), stdio.getStdio().getCommandList());
    assertEquals("private-env", stdio.getStdio().getEnvMap().get("TOKEN"));
    assertEquals("https://mcp.example/api", http.getHttp().getUrl());
    assertEquals("private-header", http.getHttp().getHeadersMap().get("Authorization"));

    McpConfiguration publicProtocol =
        McpConfiguration.parseFrom(
            DaemonConfigProtocolMapper.toCapabilityConfigs(DaemonConfigCodec.redact(config))
                .get("mcp"));
    assertFalse(publicProtocol.getServers(0).getHttp().containsHeaders("Authorization"));
    assertFalse(publicProtocol.getServers(1).getStdio().containsEnv("TOKEN"));
  }
}
