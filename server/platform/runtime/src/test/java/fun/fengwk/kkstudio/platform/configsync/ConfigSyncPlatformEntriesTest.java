package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
    Map<String, Object> config = new LinkedHashMap<>();
    config.put("proxyUrl", "http://127.0.0.1:7890");
    config.put("builtinAgentsMdPaths", List.of("~/.agents/AGENTS.md", "/etc/agents.md"));
    var mcp =
        entries
            .parseServer(
                new ConfigSyncEntry(Map.of("name", "ordinary", "config", server), "mcpServers[0]"),
                new ArrayList<>(),
                new ArrayList<>())
            .config();
    Map<String, Object> raw = new LinkedHashMap<>();
    raw.put("name", "development");
    raw.put("note", " local ");
    raw.put("mcpServerNames", List.of("ordinary"));
    raw.put("skillPackageNames", List.of("second", "first"));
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
    assertNotNull(mcp);
    assertEquals(List.of("ordinary"), spec.mcpServerNames());
    assertEquals(List.of("second", "first"), spec.skillPackageNames());
    assertEquals("Search tools", mcp.getDescription());
    assertEquals(30, mcp.getTimeoutSeconds());
    assertEquals("~/project", mcp.getCwd());
    assertEquals(List.of("search"), mcp.getIncludeTools());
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

    Map<String, Object> withUnknownConfigField = validEntry();
    withUnknownConfigField.put("daemonConfig", Map.of("unexpected", "x"));
    assertThrows(
        DomainException.class,
        () ->
            entries.parseEnvironment(
                new ConfigSyncEntry(withUnknownConfigField, "environments[0]"),
                new ArrayList<>(),
                new ArrayList<>()));

    Map<String, Object> withRetiredLspConfig = validEntry();
    withRetiredLspConfig.put(
        "daemonConfig",
        Map.of(
            "lsp",
            Map.of(
                "servers",
                Map.of(
                    "java", Map.of("command", List.of("jdtls"), "extensions", List.of(".java"))))));
    assertThrows(
        DomainException.class,
        () ->
            entries.parseEnvironment(
                new ConfigSyncEntry(withRetiredLspConfig, "environments[0]"),
                new ArrayList<>(),
                new ArrayList<>()));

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
      var rejected =
          assertThrows(
              DomainException.class,
              () ->
                  entries.parseServer(
                      new ConfigSyncEntry(
                          Map.of("name", "private", "config", server), "mcpServers[0]"),
                      new ArrayList<>(),
                      new ArrayList<>()));
      assertFalse(rejected.getMessage().contains("hidden"));
      assertFalse(error.getMessage().contains("hidden"));
    }
  }

  @Test
  void rejectsEmbeddedMcpEvenWhenEmptyAndRequiresObjectConfig() {
    for (Object mcpServers : Arrays.asList(null, Map.of())) {
      Map<String, Object> config = new LinkedHashMap<>();
      config.put("mcpServers", mcpServers);
      Map<String, Object> raw = validEntry();
      raw.put("daemonConfig", config);
      assertThrows(
          DomainException.class,
          () ->
              entries.parseEnvironment(
                  new ConfigSyncEntry(raw, "environments[0]"),
                  new ArrayList<>(),
                  new ArrayList<>()));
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

  @Test
  void rejectsInvalidPackageNamesInDefinitionsAndEnvironmentSelections() {
    for (String name : List.of("", " ", "builtin", "Builtin", "a\nb", "x".repeat(129))) {
      var definition =
          Map.<String, Object>of(
              "name",
              name,
              "repository",
              "https://git.example.com/a",
              "branch",
              "main",
              "commitId",
              "a".repeat(40));
      assertThrows(
          DomainException.class,
          () ->
              entries.parsePackage(
                  new ConfigSyncEntry(definition, "skillPackages[0]"),
                  new ArrayList<>(),
                  new ArrayList<>()));
      var environment = validEntry();
      environment.put("skillPackageNames", List.of(name));
      assertThrows(
          DomainException.class,
          () ->
              entries.parseEnvironment(
                  new ConfigSyncEntry(environment, "environments[0]"),
                  new ArrayList<>(),
                  new ArrayList<>()));
    }
  }

  private static Map<String, Object> validEntry() {
    Map<String, Object> raw = new LinkedHashMap<>();
    raw.put("name", "development");
    raw.put("daemonConfig", Map.of());
    return raw;
  }
}
