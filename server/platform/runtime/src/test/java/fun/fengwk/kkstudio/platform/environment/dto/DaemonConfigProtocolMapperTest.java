package fun.fengwk.kkstudio.platform.environment.dto;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.daemon.protocol.DaemonConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalAgentConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.McpConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.ProcessConfiguration;
import fun.fengwk.kkstudio.platform.environment.config.DaemonConfigCodec;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Capability declarations are encoded independently of foundation settings. */
class DaemonConfigProtocolMapperTest {

  @Test
  void rejectsProtectedVariablesEvenOnDisabledServers() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            DaemonConfigCodec.read(
                """
        {"mcpServers":{"a":{"type":"stdio","command":"mcp","enabled":false,"env":{"KK_PRIVATE":"x"}}}}
        """));
  }

  @Test
  void isolatesProcessVariablesFromMcpAndFoundation() throws Exception {
    var config =
        DaemonConfigCodec.read(
            """
        {"mcpServers":{"a":{"type":"stdio","command":"mcp","env":{"TEST":"a","ONLY_A":"a"}},
                       "b":{"type":"stdio","command":"mcp"}}}
        """);
    config.setEnvironmentVariables(Map.of("TEST", "common"));
    config.setSkillVariables(Map.of("TEST", "package", "ONLY_SKILL", "fixture"));
    var payloads =
        DaemonConfigProtocolMapper.toCapabilityConfigs(DaemonConfigCodec.validate(config));
    assertEquals(
        config.getSkillVariables(),
        ProcessConfiguration.parseFrom(payloads.get("process.exec")).getVariablesMap());
    var servers = McpConfiguration.parseFrom(payloads.get("mcp")).getServersList();
    assertEquals(Map.of("TEST", "a", "ONLY_A", "a"), servers.get(0).getStdio().getEnvMap());
    assertEquals(config.getEnvironmentVariables(), servers.get(1).getStdio().getEnvMap());
    assertTrue(DaemonConfigProtocolMapper.toProtocol(config).getAllFields().isEmpty());
    assertFalse(config.toString().contains("fixture"));
    for (String name : List.of("PaTh", "kk_cli", "KK_EXECUTION_HANDLE", "NODE_OPTIONS", "A=B")) {
      config.setSkillVariables(Map.of(name, "fixture"));
      assertThrows(IllegalArgumentException.class, () -> DaemonConfigCodec.validate(config));
    }
  }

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
  void projectsLocalAgentWithoutLspConfiguration() throws Exception {
    DaemonConfigDTO config =
        DaemonConfigCodec.read("{\"localAgent\":{\"maxConcurrentSessions\":12}}");

    var capabilityConfigs = DaemonConfigProtocolMapper.toCapabilityConfigs(config);
    LocalAgentConfiguration localAgent =
        LocalAgentConfiguration.parseFrom(capabilityConfigs.get("local-agent"));

    assertEquals(Set.of("local-agent", "mcp", "process.exec"), capabilityConfigs.keySet());
    assertEquals(12, localAgent.getMaxConcurrentSessions());
    assertTrue(DaemonConfigProtocolMapper.toProtocol(config).getAllFields().isEmpty());
  }

  @Test
  void emitsEmptyPayloadsForOmittedCapabilitiesSoAppliedConfigsCanBeCleared() throws Exception {
    DaemonConfigDTO configured =
        DaemonConfigCodec.read(
            "{\"localAgent\":{\"maxConcurrentSessions\":12},"
                + "\"mcpServers\":{\"api\":{\"type\":\"http\","
                + "\"url\":\"https://mcp.example/api\"}}}");
    Map<String, ByteString> current = DaemonConfigProtocolMapper.toCapabilityConfigs(configured);
    Map<String, ByteString> cleared =
        DaemonConfigProtocolMapper.toCapabilityConfigs(
            DaemonConfigCodec.validate(new DaemonConfigDTO()));

    assertEquals(Set.of("local-agent", "mcp", "process.exec"), cleared.keySet());
    assertEquals(current.keySet(), cleared.keySet());
    assertNotEquals(current.get("local-agent"), cleared.get("local-agent"));
    assertNotEquals(current.get("mcp"), cleared.get("mcp"));
    assertEquals(
        LocalAgentConfiguration.newBuilder().setMaxConcurrentSessions(4).build().toByteString(),
        cleared.get("local-agent"));
    assertEquals(McpConfiguration.getDefaultInstance().toByteString(), cleared.get("mcp"));
  }

  @Test
  void mapsEnabledMcpFieldsAndOmitsDisabledServers() throws Exception {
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
    config.setLocalAgent(new DaemonLocalAgentConfiguration());
    config.setMcpServers(Map.of("search", stdio, "disabled", disabledMcp));

    Map<String, ByteString> capabilityConfigs =
        DaemonConfigProtocolMapper.toCapabilityConfigs(config);
    McpConfiguration mcpProtocol = McpConfiguration.parseFrom(capabilityConfigs.get("mcp"));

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
  }
}
