package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Tests portable environment parsing, including MCP secret rejection and unknown-field errors. */
class ConfigSyncPlatformEntriesTest {

  private final ConfigSyncPlatformEntries entries =
      new ConfigSyncPlatformEntries(new ConfigSyncYaml());

  // An environment with an ordinary MCP server remains portable and is normalized.
  @Test
  void acceptsOrdinaryEnvironmentAndMcpConfiguration() {
    Map<String, Object> server = new LinkedHashMap<>();
    server.put("type", "stdio");
    server.put("command", "mcp-server");
    server.put("description", "  Search tools  ");
    server.put("timeoutSeconds", 30);
    server.put("cwd", "~/project");
    server.put("includeTools", List.of("search"));
    Map<String, Object> lspServer = new LinkedHashMap<>();
    lspServer.put("command", List.of("jdtls"));
    lspServer.put("extensions", List.of(".java"));
    lspServer.put("env", Map.of("JAVA_HOME", "/jdk"));
    Map<String, Object> config = new LinkedHashMap<>();
    config.put("proxyUrl", "http://127.0.0.1:7890");
    config.put("builtinAgentsMdPaths", List.of("~/.agents/AGENTS.md", "/etc/agents.md"));
    config.put("lsp", Map.of("servers", Map.of("java", lspServer)));
    config.put("mcpServers", Map.of("ordinary", server));
    Map<String, Object> raw = new LinkedHashMap<>();
    raw.put("name", "development");
    raw.put("note", " local ");
    raw.put("daemonConfig", config);
    List<String> declared = new ArrayList<>();

    var spec =
        entries.parseEnvironment(
            new ConfigSyncEntry(raw, "environments[0]"), new ArrayList<>(), declared);

    assertEquals(List.of("development"), declared);
    assertEquals("development", spec.name());
    assertEquals("local", spec.note());
    assertEquals("http://127.0.0.1:7890", spec.daemonConfig().getProxyUrl());
    assertEquals(
        List.of("~/.agents/AGENTS.md", "/etc/agents.md"),
        spec.daemonConfig().getBuiltinAgentsMdPaths());
    assertNotNull(spec.daemonConfig().getMcpServers().get("ordinary"));
    assertEquals(
        "Search tools", spec.daemonConfig().getMcpServers().get("ordinary").getDescription());
    assertEquals(30, spec.daemonConfig().getMcpServers().get("ordinary").getTimeoutSeconds());
    assertEquals("~/project", spec.daemonConfig().getMcpServers().get("ordinary").getCwd());
    assertEquals(
        List.of("search"), spec.daemonConfig().getMcpServers().get("ordinary").getIncludeTools());
    assertEquals(
        Map.of("JAVA_HOME", "/jdk"),
        spec.daemonConfig().getLsp().getServers().get("java").getEnv());
  }

  // Unknown fields and MCP secret maps are rejected without leaking secret values.
  @Test
  void rejectsEntryFieldsNestedFieldsAndMcpSecrets() {
    Map<String, Object> withUnknownEntryField = validEntry();
    withUnknownEntryField.put("extra", true);
    assertThrows(
        DomainException.class,
        () ->
            entries.parseEnvironment(
                new ConfigSyncEntry(withUnknownEntryField, "environments[0]"),
                new ArrayList<>(),
                new ArrayList<>()));

    for (String field : List.of("studioUrl", "builtinAgentsMdPath")) {
      Map<String, Object> nestedConfig = new LinkedHashMap<>();
      nestedConfig.put(field, "https://studio.example.com");
      Map<String, Object> withUnknownConfigField = validEntry();
      withUnknownConfigField.put("daemonConfig", nestedConfig);
      assertThrows(
          DomainException.class,
          () ->
              entries.parseEnvironment(
                  new ConfigSyncEntry(withUnknownConfigField, "environments[0]"),
                  new ArrayList<>(),
                  new ArrayList<>()));
    }
    for (String field : List.of("initializationOptions", "settings")) {
      Map<String, Object> lspServer = new LinkedHashMap<>();
      lspServer.put("command", List.of("jdtls"));
      lspServer.put("extensions", List.of(".java"));
      lspServer.put(field, Map.of());
      Map<String, Object> daemonConfig =
          Map.of("lsp", Map.of("servers", Map.of("java", lspServer)));
      Map<String, Object> withRemovedLspField = validEntry();
      withRemovedLspField.put("daemonConfig", daemonConfig);
      assertThrows(
          DomainException.class,
          () ->
              entries.parseEnvironment(
                  new ConfigSyncEntry(withRemovedLspField, "environments[0]"),
                  new ArrayList<>(),
                  new ArrayList<>()));
    }

    Map<String, Object> explicitNullConfig = new LinkedHashMap<>();
    explicitNullConfig.put("builtinAgentsMdPaths", null);
    Map<String, Object> withNullBuiltinPaths = validEntry();
    withNullBuiltinPaths.put("daemonConfig", explicitNullConfig);
    assertThrows(
        DomainException.class,
        () ->
            entries.parseEnvironment(
                new ConfigSyncEntry(withNullBuiltinPaths, "environments[0]"),
                new ArrayList<>(),
                new ArrayList<>()));

    for (String secretField : List.of("env", "headers")) {
      Map<String, Object> server = new LinkedHashMap<>();
      server.put(secretField, Map.of("TOKEN", "hidden"));
      Map<String, Object> config = new LinkedHashMap<>();
      config.put("mcpServers", Map.of("private", server));
      Map<String, Object> raw = validEntry();
      raw.put("daemonConfig", config);
      DomainException error =
          assertThrows(
              DomainException.class,
              () ->
                  entries.parseEnvironment(
                      new ConfigSyncEntry(raw, "environments[0]"),
                      new ArrayList<>(),
                      new ArrayList<>()));
      assertTrue(error.getMessage().contains("MCP secret maps"));
      assertFalse(error.getMessage().contains("hidden"));
    }
  }

  // Missing/empty MCP maps are allowed, while malformed server/config shapes fail.
  @Test
  void acceptsMcpServerMapsWithoutSecretMapsAndRequiresObjectConfig() {
    for (Object mcpServers : Arrays.asList(null, Map.of())) {
      Map<String, Object> config = new LinkedHashMap<>();
      config.put("mcpServers", mcpServers);
      Map<String, Object> raw = validEntry();
      raw.put("daemonConfig", config);
      var parsed =
          entries.parseEnvironment(
              new ConfigSyncEntry(raw, "environments[0]"), new ArrayList<>(), new ArrayList<>());
      assertNotNull(parsed);
      assertEquals(List.of("~/.agents/AGENTS.md"), parsed.daemonConfig().getBuiltinAgentsMdPaths());
    }
    Map<String, Object> invalidServers = new LinkedHashMap<>();
    invalidServers.put("mcpServers", "not-a-map");
    Map<String, Object> invalidServersEntry = validEntry();
    invalidServersEntry.put("daemonConfig", invalidServers);
    assertThrows(
        DomainException.class,
        () ->
            entries.parseEnvironment(
                new ConfigSyncEntry(invalidServersEntry, "environments[0]"),
                new ArrayList<>(),
                new ArrayList<>()));
    Map<String, Object> invalid = validEntry();
    invalid.put("daemonConfig", "not-an-object");
    assertThrows(
        DomainException.class,
        () ->
            entries.parseEnvironment(
                new ConfigSyncEntry(invalid, "environments[0]"),
                new ArrayList<>(),
                new ArrayList<>()));
  }

  private static Map<String, Object> validEntry() {
    Map<String, Object> raw = new LinkedHashMap<>();
    raw.put("name", "development");
    raw.put("daemonConfig", Map.of());
    return raw;
  }
}
