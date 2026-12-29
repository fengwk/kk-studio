package fun.fengwk.kkstudio.platform.environment.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilityConfig;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlFraming;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolException;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvironmentConfig;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigProtocolMapper;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonLocalAgentConfiguration;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonMcpServerConfiguration;
import fun.fengwk.kkstudio.platform.environment.dto.McpSecretUpdateDTO;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.IntStream;

class DaemonConfigCodecTest {
  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  @Test
  void enforcesShared2048CharacterLimitOnProxyAndMcpHttpUrls() {
    String longHost =
        "h".repeat(ControlProtocolValidator.MAX_CONFIG_URL_CHARS - "http://:8080".length());
    String proxyAtLimit = "http://" + longHost + ":8080";
    DaemonConfigDTO proxyDto = basic();
    proxyDto.setProxyUrl(proxyAtLimit);
    assertEquals(proxyAtLimit, DaemonConfigCodec.validate(proxyDto).getProxyUrl());
    proxyDto.setProxyUrl(proxyAtLimit.replace(":8080", "x:8080"));
    assertThrows(IllegalArgumentException.class, () -> DaemonConfigCodec.validate(proxyDto));

    String urlAtLimit =
        "https://"
            + "h".repeat(ControlProtocolValidator.MAX_CONFIG_URL_CHARS - "https:///mcp".length())
            + "/mcp";
    assertEquals(
        urlAtLimit,
        DaemonConfigCodec.read(
                "{\"mcpServers\":{\"search\":{\"type\":\"http\",\"url\":\"" + urlAtLimit + "\"}}}")
            .getMcpServers()
            .get("search")
            .getUrl());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            DaemonConfigCodec.read(
                "{\"mcpServers\":{\"search\":{\"type\":\"http\",\"url\":\""
                    + urlAtLimit
                    + "x\"}}}"));
  }

  @Test
  void builtinAgentsMdPathsDefaultAndRoundTrip() {
    DaemonConfigDTO defaults = DaemonConfigCodec.read("{}");
    assertEquals(List.of("~/.agents/AGENTS.md"), defaults.getBuiltinAgentsMdPaths());
    assertEquals(
        defaults.getBuiltinAgentsMdPaths(),
        DaemonConfigCodec.read(DaemonConfigCodec.write(defaults)).getBuiltinAgentsMdPaths());

    DaemonConfigDTO configured =
        DaemonConfigCodec.read(
            "{\"builtinAgentsMdPaths\":[\"/etc/agents.md\",\"C:\\\\agents.md\","
                + "\"\\\\\\\\server\\\\share\\\\AGENTS.md\",\"$HOME\",\"${HOME}\","
                + "\"~\\\\agents.md\",\"$HOME\\\\agents.md\",\"${HOME}/agents.md\"]}");
    assertEquals(
        List.of(
            "/etc/agents.md",
            "C:\\agents.md",
            "\\\\server\\share\\AGENTS.md",
            "$HOME",
            "${HOME}",
            "~\\agents.md",
            "$HOME\\agents.md",
            "${HOME}/agents.md"),
        configured.getBuiltinAgentsMdPaths());
    assertEquals(
        configured.getBuiltinAgentsMdPaths(),
        DaemonConfigCodec.read(DaemonConfigCodec.write(configured)).getBuiltinAgentsMdPaths());

    DaemonConfigDTO copied = DaemonConfigCodec.validate(configured);
    assertEquals(configured.getBuiltinAgentsMdPaths(), copied.getBuiltinAgentsMdPaths());
    assertTrue(copied.getBuiltinAgentsMdPaths() != configured.getBuiltinAgentsMdPaths());
    assertEquals(
        List.of(),
        DaemonConfigCodec.read("{\"builtinAgentsMdPaths\":[]}").getBuiltinAgentsMdPaths());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"builtinAgentsMdPath\":\"/etc/agents.md\"}",
        "{\"builtinAgentsMdPaths\":null}",
        "{\"builtinAgentsMdPaths\":\"/etc/agents.md\"}",
        "{\"builtinAgentsMdPaths\":[\"relative.md\"]}",
        "{\"builtinAgentsMdPaths\":[\"\"]}",
        "{\"builtinAgentsMdPaths\":[\"/a\",\"/a\"]}",
        "{\"builtinAgentsMdPaths\":[\"/a\\u0001\"]}"
      })
  void rejectsInvalidBuiltinAgentsMdPaths(String json) {
    assertThrows(IllegalArgumentException.class, () -> DaemonConfigCodec.read(json));
  }

  @Test
  void acceptsEmptyAndMaximumBuiltinAgentsMdPaths() {
    List<String> maximum = IntStream.range(0, 16).mapToObj(index -> "/agents-" + index).toList();
    DaemonConfigDTO config = new DaemonConfigDTO();
    config.setBuiltinAgentsMdPaths(List.of());
    assertEquals(List.of(), DaemonConfigCodec.validate(config).getBuiltinAgentsMdPaths());
    config.setBuiltinAgentsMdPaths(maximum);
    assertEquals(16, DaemonConfigCodec.validate(config).getBuiltinAgentsMdPaths().size());
    config.setBuiltinAgentsMdPaths(
        IntStream.range(0, 17).mapToObj(index -> "/agents-" + index).toList());
    assertThrows(IllegalArgumentException.class, () -> DaemonConfigCodec.validate(config));
    config.setBuiltinAgentsMdPaths(List.of("/" + "a".repeat(4095)));
    assertEquals(
        4096, DaemonConfigCodec.validate(config).getBuiltinAgentsMdPaths().get(0).length());
    config.setBuiltinAgentsMdPaths(List.of("/" + "a".repeat(4096)));
    assertThrows(IllegalArgumentException.class, () -> DaemonConfigCodec.validate(config));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"http://127.0.0.1:7890", "HTTP://proxy.internal:3128/", "http://[::1]:8080"})
  void acceptsUnauthenticatedHttpProxy(String proxyUrl) {
    DaemonConfigDTO config = basic();
    config.setProxyUrl(proxyUrl);
    assertNotNull(DaemonConfigCodec.validate(config).getProxyUrl());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        " ",
        "https://proxy:8080",
        "http://user:SECRET@proxy:8080",
        "http://proxy:8080/path",
        "http://proxy:8080?SECRET",
        "http://proxy:8080#SECRET",
        "http://proxy",
        "http://proxy:",
        "http://proxy:0",
        "http://proxy:65536",
        "socks://proxy:1080"
      })
  void normalizesBlankProxyToNullAndRejectsOtherShapes(String proxyUrl) {
    DaemonConfigDTO config = basic();
    config.setProxyUrl(proxyUrl);
    if (proxyUrl.isBlank()) {
      assertNull(DaemonConfigCodec.validate(config).getProxyUrl());
      return;
    }
    assertSafe(() -> DaemonConfigCodec.validate(config), "daemonConfig.proxyUrl");
  }

  @Test
  void parsesAndWritesStudioMcpFieldsWithDefaults() throws Exception {
    DaemonConfigDTO parsed =
        DaemonConfigCodec.read(
            "{\"mcpServers\":{\"tools\":{\"type\":\"stdio\",\"command\":\"mcp\","
                + "\"description\":\"  Local tools  \",\"timeoutSeconds\":60,\"cwd\":\"~/work\","
                + "\"includeTools\":[\"search\"],\"excludeTools\":[\"write\"]}}}");

    var mcp = parsed.getMcpServers().get("tools");
    assertTrue(mcp.isEnabled());
    assertEquals("Local tools", mcp.getDescription());
    assertEquals(60, mcp.getTimeoutSeconds());
    assertEquals("~/work", mcp.getCwd());
    assertEquals(List.of("search"), mcp.getIncludeTools());
    assertEquals(List.of("write"), mcp.getExcludeTools());

    String canonical = DaemonConfigCodec.write(parsed);
    assertTrue(canonical.contains("\"enabled\":true"));
    assertTrue(canonical.contains("\"excludeTools\":[\"write\"]"));
    DaemonConfigDTO defaults =
        DaemonConfigCodec.read(
            "{\"mcpServers\":{\"tools\":{\"type\":\"stdio\",\"command\":\"mcp\"}}}");
    assertEquals(List.of(), defaults.getMcpServers().get("tools").getIncludeTools());
    assertEquals(List.of(), defaults.getMcpServers().get("tools").getExcludeTools());
  }

  @Test
  void acceptsPortableWindowsCwdAndNormalizesBlankDescription() {
    DaemonConfigDTO config =
        DaemonConfigCodec.read(
            "{\"mcpServers\":{\"x\":{\"type\":\"stdio\",\"command\":\"mcp\","
                + "\"cwd\":\"C:\\\\workspace\",\"description\":\"   \"}}}");
    assertEquals("C:\\workspace", config.getMcpServers().get("x").getCwd());
    assertNull(config.getMcpServers().get("x").getDescription());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"mcpServers\":{\"x\":{\"type\":\"stdio\",\"command\":\"mcp\",\"timeoutSeconds\":1.5}}}",
        "{\"mcpServers\":{\"x\":{\"type\":\"stdio\",\"command\":\"mcp\",\"timeoutSeconds\":3601}}}",
        "{\"mcpServers\":{\"x\":{\"type\":\"stdio\",\"command\":\"mcp\",\"cwd\":\"relative\"}}}",
        "{\"mcpServers\":{\"x\":{\"type\":\"http\",\"url\":\"https://host\",\"cwd\":\"/tmp\"}}}",
        "{\"mcpServers\":{\"x\":{\"type\":\"stdio\",\"command\":\"mcp\",\"includeTools\":[\"x\",\"x\"]}}}",
        "{\"mcpServers\":{\"x\":{\"type\":\"stdio\",\"command\":\"mcp\",\"includeTools\":[\"bad\\nname\"]}}}",
        "{\"mcpServers\":{\"x\":{\"type\":\"stdio\",\"command\":\"mcp\",\"excludeTools\":[\"bad\\u0000name\"]}}}"
      })
  void rejectsInvalidStudioFields(String json) {
    assertThrows(IllegalArgumentException.class, () -> DaemonConfigCodec.read(json));
  }

  @Test
  void rejectsUnpairedSurrogateInMcpToolNames() {
    DaemonConfigDTO config = basic();
    DaemonMcpServerConfiguration mcp = new DaemonMcpServerConfiguration();
    mcp.setType("stdio");
    mcp.setCommand("mcp");
    mcp.setIncludeTools(List.of("bad\uD800tool"));
    config.setMcpServers(Map.of("x", mcp));
    assertSafe(
        () -> DaemonConfigCodec.validate(config), "daemonConfig.mcpServers.x.includeTools[0]");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "null",
        "[]",
        "true",
        "{\"proxyUrl\":1}",
        "{\"bashExecutable\":[]}",
        "{\"SECRET\":\"SECRET\"}",
      })
  void rejectsWrongStructure(String json) throws Exception {
    var node = MAPPER.readTree(json);
    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> DaemonConfigCodec.parse(node));
    assertTrue(error.getMessage().startsWith("daemonConfig"));
    assertNull(error.getCause());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "null",
        "{\"servers\":{\"java\":{\"command\":[\"jdtls\"],\"extensions\":[\".java\"]}}}"
      })
  void rejectsRetiredPlatformLspConfiguration(String value) {
    assertSafe(
        () -> DaemonConfigCodec.read("{\"lsp\":" + value + "}"), "daemonConfig.lsp: unknown field");
  }

  @Test
  void optionalNullsAreAccepted() throws Exception {
    DaemonConfigDTO config =
        DaemonConfigCodec.parse(MAPPER.readTree("{\"bashExecutable\":null,\"proxyUrl\":null}"));
    assertNull(config.getProxyUrl());
    assertThrows(IllegalArgumentException.class, () -> DaemonConfigCodec.validate(null));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "  ",
        "SECRET\n",
        "SECRET\r",
        "SECRET\t",
        "SECRET\u0000",
        "SECRET\u0085",
        "SECRET\u2028",
        "SECRET\u2029"
      })
  void rejectsBlankOrControlledText(String text) {
    DaemonConfigDTO config = basic();
    config.setBashExecutable(text);
    assertSafe(() -> DaemonConfigCodec.validate(config), "daemonConfig.bashExecutable");
  }

  @Test
  void strictReaderRejectsDuplicateKeysAndTrailingTokensWithoutLeak() {
    for (String json :
        List.of(
            "{\"proxyUrl\":\"http://host:8080\",\"proxyUrl\":\"SECRET\"}",
            "{\"mcpServers\":{\"java\":{},\"java\":{\"SECRET\":true}}}",
            "{} {\"SECRET\":true}",
            "{\"proxyUrl\":\"SECRET")) {
      assertSafe(() -> DaemonConfigCodec.read(json), "daemonConfig");
    }
    assertThrows(IllegalArgumentException.class, () -> DaemonConfigCodec.read(null));
  }

  @Test
  void emptyObjectUsesCanonicalConfigWithExplicitNullOptionalValues() throws Exception {
    DaemonConfigDTO config = DaemonConfigCodec.read("{}");
    String json = DaemonConfigCodec.write(config);
    JsonNode node = MAPPER.readTree(json);
    assertTrue(node.has("proxyUrl"));
    assertTrue(node.get("proxyUrl").isNull());
    assertTrue(node.has("bashExecutable"));
    assertTrue(node.get("bashExecutable").isNull());
    assertEquals(
        Set.of("bashExecutable", "proxyUrl", "mcpServers", "builtinAgentsMdPaths", "localAgent"),
        Set.copyOf(node.propertyNames()));
  }

  @Test
  void parsesAgentsMdPathsAndMcpServersAndDefaultsLocalAgentLimit() throws Exception {
    DaemonConfigDTO config =
        DaemonConfigCodec.read(
            "{\"builtinAgentsMdPaths\":[\"/etc/agents.md\"],"
                + "\"mcpServers\":{\"search\":{\"type\":\"stdio\",\"command\":\"mcp-search\","
                + "\"args\":[\"--stdio\"],\"env\":{\"TOKEN\":\"private-token\"}}}}");
    assertEquals(4, config.getLocalAgent().getMaxConcurrentSessions());
    assertEquals(List.of("/etc/agents.md"), config.getBuiltinAgentsMdPaths());
    assertEquals("private-token", config.getMcpServers().get("search").getEnv().get("TOKEN"));
    assertEquals(
        4,
        DaemonConfigCodec.read(DaemonConfigCodec.write(config))
            .getLocalAgent()
            .getMaxConcurrentSessions());
  }

  @Test
  void writeRejectsRedactedViewAndReadRejectsSecretConfiguredField() {
    DaemonConfigDTO config =
        DaemonConfigCodec.read(
            "{\"mcpServers\":{"
                + "\"search\":{\"type\":\"stdio\",\"command\":\"mcp\","
                + "\"env\":{\"TOKEN\":\"private-env\"}},"
                + "\"api\":{\"type\":\"http\",\"url\":\"https://mcp.example/api\","
                + "\"headers\":{\"Authorization\":\"private-header\"}}}}");
    assertTrue(DaemonConfigCodec.write(config).contains("private-env"));
    assertFalse(DaemonConfigCodec.write(config).contains("secretConfigured"));

    DaemonConfigDTO view = DaemonConfigCodec.validate(config);
    view.getMcpServers()
        .values()
        .forEach(server -> server.setSecretConfigured(Map.of("env.TOKEN", true)));
    assertThrows(IllegalArgumentException.class, () -> DaemonConfigCodec.write(view));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            DaemonConfigCodec.read(
                "{\"mcpServers\":{\"search\":{\"type\":\"stdio\",\"command\":\"mcp\","
                    + "\"secretConfigured\":{\"env.TOKEN\":true}}}}"));
  }

  @Test
  void appliesMcpSecretPatchesWithoutMutatingEitherConfig() {
    DaemonConfigDTO current = basic();
    DaemonMcpServerConfiguration previousStdio = new DaemonMcpServerConfiguration();
    previousStdio.setType("stdio");
    previousStdio.setCommand("mcp");
    previousStdio.setEnv(new LinkedHashMap<>());
    previousStdio.getEnv().put("KEEP", "old");
    previousStdio.getEnv().put("REMOVE", "old");
    DaemonMcpServerConfiguration previousHttp = new DaemonMcpServerConfiguration();
    previousHttp.setType("http");
    previousHttp.setUrl("https://mcp.example/api");
    previousHttp.setHeaders(new LinkedHashMap<>());
    previousHttp.getHeaders().put("KEEP_AUTH", "old");
    previousHttp.getHeaders().put("REMOVE_AUTH", "old");
    Map<String, DaemonMcpServerConfiguration> previousServers = new LinkedHashMap<>();
    previousServers.put("search", previousStdio);
    previousServers.put("api", previousHttp);
    current.setMcpServers(previousServers);

    DaemonConfigDTO input = basic();
    DaemonMcpServerConfiguration inputStdio = new DaemonMcpServerConfiguration();
    inputStdio.setType("stdio");
    inputStdio.setCommand("mcp");
    inputStdio.setEnabled(false);
    inputStdio.setDescription("Search");
    inputStdio.setTimeoutSeconds(45);
    inputStdio.setCwd("C:\\workspace");
    inputStdio.setIncludeTools(List.of("find"));
    inputStdio.setExcludeTools(List.of("write"));
    DaemonMcpServerConfiguration inputHttp = new DaemonMcpServerConfiguration();
    inputHttp.setType("http");
    inputHttp.setUrl("https://mcp.example/api");
    Map<String, DaemonMcpServerConfiguration> inputServers = new LinkedHashMap<>();
    inputServers.put("search", inputStdio);
    inputServers.put("api", inputHttp);
    input.setMcpServers(inputServers);
    McpSecretUpdateDTO patch = new McpSecretUpdateDTO();
    patch.setEnv(
        new LinkedHashMap<>(
            Map.of(
                "KEEP", SecretUpdate.keep(),
                "UPDATE", new SecretUpdate(SecretUpdate.Operation.SET, "new"),
                "REMOVE", SecretUpdate.clear())));
    McpSecretUpdateDTO httpPatch = new McpSecretUpdateDTO();
    httpPatch.setHeaders(
        new LinkedHashMap<>(
            Map.of(
                "KEEP_AUTH", SecretUpdate.keep(),
                "UPDATE_AUTH", new SecretUpdate(SecretUpdate.Operation.SET, "header-new"),
                "REMOVE_AUTH", SecretUpdate.clear())));

    DaemonConfigDTO updated =
        DaemonConfigCodec.applySecretUpdates(
            input, current, Map.of("search", patch, "api", httpPatch));
    assertFalse(updated.getMcpServers().get("search").isEnabled());
    assertEquals("Search", updated.getMcpServers().get("search").getDescription());
    assertEquals(45, updated.getMcpServers().get("search").getTimeoutSeconds());
    assertEquals("C:\\workspace", updated.getMcpServers().get("search").getCwd());
    assertEquals(List.of("find"), updated.getMcpServers().get("search").getIncludeTools());
    assertEquals(List.of("write"), updated.getMcpServers().get("search").getExcludeTools());
    assertEquals("old", updated.getMcpServers().get("search").getEnv().get("KEEP"));
    assertEquals("new", updated.getMcpServers().get("search").getEnv().get("UPDATE"));
    assertFalse(updated.getMcpServers().get("search").getEnv().containsKey("REMOVE"));
    assertEquals("old", updated.getMcpServers().get("api").getHeaders().get("KEEP_AUTH"));
    assertEquals("header-new", updated.getMcpServers().get("api").getHeaders().get("UPDATE_AUTH"));
    assertFalse(updated.getMcpServers().get("api").getHeaders().containsKey("REMOVE_AUTH"));
    assertEquals(
        List.of("KEEP", "UPDATE"),
        List.copyOf(updated.getMcpServers().get("search").getEnv().keySet()));
    assertNull(input.getMcpServers().get("search").getEnv());
    assertNull(input.getMcpServers().get("api").getHeaders());
    assertEquals("old", current.getMcpServers().get("search").getEnv().get("REMOVE"));
    assertEquals("old", current.getMcpServers().get("api").getHeaders().get("REMOVE_AUTH"));
  }

  @Test
  void createSecretPatchesRequireSetOperations() {
    DaemonConfigDTO input = basic();
    DaemonMcpServerConfiguration server = new DaemonMcpServerConfiguration();
    server.setType("stdio");
    server.setCommand("mcp");
    input.setMcpServers(new LinkedHashMap<>(Map.of("server", server)));
    McpSecretUpdateDTO patch = new McpSecretUpdateDTO();
    patch.setEnv(Map.of("TOKEN", SecretUpdate.keep()));
    assertThrows(
        IllegalArgumentException.class,
        () -> DaemonConfigCodec.applySecretUpdates(input, null, Map.of("server", patch)));

    patch.setEnv(Map.of("TOKEN", new SecretUpdate(SecretUpdate.Operation.SET, "new")));
    assertEquals(
        "new",
        DaemonConfigCodec.applySecretUpdates(input, null, Map.of("server", patch))
            .getMcpServers()
            .get("server")
            .getEnv()
            .get("TOKEN"));
  }

  @Test
  void secretPatchUsesSharedSecretUpdateWireShape() throws Exception {
    McpSecretUpdateDTO patch =
        MAPPER.readValue(
            "{\"env\":{\"TOKEN\":{\"operation\":\"SET\",\"value\":\"private-value\"}}}",
            McpSecretUpdateDTO.class);
    assertEquals(SecretUpdate.Operation.SET, patch.getEnv().get("TOKEN").operation());
    assertFalse(patch.toString().contains("private-value"));
  }

  @Test
  void publicDaemonConfigBindingCannotAcceptSecretFields() throws Exception {
    DaemonConfigDTO config =
        MAPPER.readValue(
            "{\"mcpServers\":{\"server\":{\"type\":\"stdio\","
                + "\"command\":\"mcp\",\"env\":{\"TOKEN\":\"ignored\"},"
                + "\"headers\":{\"Authorization\":\"ignored\"}}}}",
            DaemonConfigDTO.class);
    assertNull(config.getMcpServers().get("server").getEnv());
    assertNull(config.getMcpServers().get("server").getHeaders());
  }

  @Test
  void acceptsLocalAgentConcurrencyAtProtocolBounds() {
    assertEquals(
        4,
        DaemonConfigCodec.read("{\"localAgent\":{}}").getLocalAgent().getMaxConcurrentSessions());
    assertEquals(
        1,
        DaemonConfigCodec.read("{\"localAgent\":{\"maxConcurrentSessions\":1}}")
            .getLocalAgent()
            .getMaxConcurrentSessions());
    assertEquals(
        128,
        DaemonConfigCodec.read("{\"localAgent\":{\"maxConcurrentSessions\":128}}")
            .getLocalAgent()
            .getMaxConcurrentSessions());

    DaemonConfigDTO config = basic();
    DaemonLocalAgentConfiguration localAgent = new DaemonLocalAgentConfiguration();
    localAgent.setMaxConcurrentSessions(129);
    config.setLocalAgent(localAgent);
    assertSafe(
        () -> DaemonConfigCodec.validate(config), "daemonConfig.localAgent.maxConcurrentSessions");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"builtinAgentsMdPaths\":[\"relative.md\"]}",
        "{\"localAgent\":{\"maxConcurrentSessions\":null}}",
        "{\"localAgent\":{\"maxConcurrentSessions\":0}}",
        "{\"localAgent\":{\"maxConcurrentSessions\":129}}",
        "{\"localAgent\":{\"maxConcurrentSessions\":4294967297}}",
        "{\"mcpServers\":{\"x\":{\"type\":\"http\",\"url\":\"https://host/api?token=value\"}}}",
        "{\"mcpServers\":{\"x\":{\"type\":\"http\"}}}",
        "{\"mcpServers\":{\"x\":{\"type\":\"stdio\",\"command\":\"mcp\",\"url\":\"https://host\"}}}",
        "{\"mcpServers\":{\"x\":{\"type\":\"stdio\",\"command\":\"mcp\",\"headers\":{\"Authorization\":\"secret\"}}}}",
        "{\"mcpServers\":{\"x\":{\"type\":\"http\",\"url\":\"https://host/api\",\"env\":{\"TOKEN\":\"secret\"}}}}"
      })
  void rejectsInvalidAgentsMdLocalAgentAndMcpShapes(String json) {
    assertThrows(IllegalArgumentException.class, () -> DaemonConfigCodec.read(json));
  }

  @ParameterizedTest
  @ValueSource(strings = {" /bin/bash", "/bin/bash ", " /bin/bash ", "\t/bin/bash"})
  void rejectsBashExecutableWithSurroundingWhitespace(String text) {
    DaemonConfigDTO config = basic();
    config.setBashExecutable(text);
    assertSafe(() -> DaemonConfigCodec.validate(config), "daemonConfig.bashExecutable");
  }

  /** 不成对的代理项能通过 JSON 读入但无法进入 UTF-8 wire：必须在保存阶段就拒绝，而不是下发时失败。 */
  @Test
  void rejectsUnpairedSurrogatesThatCannotBeDelivered() {
    DaemonConfigDTO bash = basic();
    bash.setBashExecutable("/bin/\ud800bash");
    assertSafe(() -> DaemonConfigCodec.validate(bash), "daemonConfig.bashExecutable");
  }

  @Test
  void boundsBashExecutableByTheProtocolLimit() {
    DaemonConfigDTO longest = basic();
    longest.setBashExecutable("/" + "a".repeat(4095));
    assertEquals(4096, DaemonConfigCodec.validate(longest).getBashExecutable().length());

    DaemonConfigDTO tooLong = basic();
    tooLong.setBashExecutable("/" + "a".repeat(4096));
    assertSafe(() -> DaemonConfigCodec.validate(tooLong), "daemonConfig.bashExecutable");
  }

  @Test
  void cardValidationIsAsStrictAsOutboundProtocolValidation() {
    assertSameAcceptance(config -> config.setBashExecutable("/bin/bash"));
    assertSameAcceptance(config -> config.setBashExecutable(" /bin/bash "));
    assertSameAcceptance(config -> config.setBashExecutable("/" + "a".repeat(4095)));
    assertSameAcceptance(config -> config.setBashExecutable("/" + "a".repeat(4096)));
    assertSameAcceptance(config -> config.setBashExecutable("/bin/\ud800bash"));
    assertSameAcceptance(config -> config.setProxyUrl("http://host:" + "1".repeat(4) + "0"));
    assertSameAcceptance(config -> config.setProxyUrl("http://" + "a".repeat(2040) + ":8080"));
    assertSameAcceptance(config -> config.setProxyUrl("http://" + "a".repeat(2041) + ":8080"));
  }

  /** The MCP capability envelope must fit in a single frame. */
  @Test
  void rejectsCapabilityConfigThatCannotFitInOneCapabilityConfigFrame() {
    String item = "j".repeat(4096);

    DaemonConfigDTO oversized = basic();
    DaemonMcpServerConfiguration mcp = new DaemonMcpServerConfiguration();
    mcp.setType("stdio");
    mcp.setCommand("mcp");
    mcp.setArgs(Collections.nCopies(127, item));
    Map<String, DaemonMcpServerConfiguration> servers = new LinkedHashMap<>();
    for (int index = 0; index < 33; index++) {
      servers.put("search_" + index, mcp);
    }
    oversized.setMcpServers(servers);
    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> DaemonConfigCodec.validate(oversized));
    assertEquals(
        "daemonConfig: must fit in a 16777212 byte CAPABILITY_CONFIG message", error.getMessage());
    assertFalse(error.getMessage().contains(item));

    servers.remove("search_32");
    servers.remove("search_31");
    DaemonConfigDTO validated = DaemonConfigCodec.validate(oversized);
    Envelope foundation = environmentConfigEnvelope(validated, Long.MAX_VALUE);
    byte[] foundationFrame = ControlProtocolCodec.encodeFrame(foundation);
    assertTrue(foundationFrame.length <= ControlFraming.MAX_OUTBOUND_BYTES);

    Map<String, ByteString> capabilities =
        DaemonConfigProtocolMapper.toCapabilityConfigs(validated);
    byte[] frame =
        ControlProtocolCodec.encodeFrame(capabilityConfigEnvelope("mcp", capabilities.get("mcp")));
    assertTrue(frame.length <= ControlFraming.MAX_OUTBOUND_BYTES);
  }

  private static void assertSameAcceptance(Consumer<DaemonConfigDTO> mutation) {
    DaemonConfigDTO config = basic();
    mutation.accept(config);
    DaemonConfigDTO validated;
    try {
      validated = DaemonConfigCodec.validate(config);
    } catch (IllegalArgumentException error) {
      return;
    }
    try {
      ControlProtocolCodec.encodeFrame(environmentConfigEnvelope(validated, 1L));
      DaemonConfigProtocolMapper.toCapabilityConfigs(validated)
          .forEach(
              (capability, payload) ->
                  ControlProtocolCodec.encodeFrame(capabilityConfigEnvelope(capability, payload)));
    } catch (ControlProtocolException error) {
      throw new AssertionError(
          "a card that passes validation must be deliverable: " + error.getMessage(), error);
    }
  }

  /** Use the canonical UUID and version width used by production CONFIG envelopes. */
  private static Envelope environmentConfigEnvelope(DaemonConfigDTO validated, long version) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.ENVIRONMENT_CONFIG)
        .setEnvironmentId("11111111-1111-4111-8111-111111111111")
        .setEnvironmentConfig(
            EnvironmentConfig.newBuilder()
                .setVersion(version)
                .setConfig(DaemonConfigProtocolMapper.toProtocol(validated))
                .build())
        .build();
  }

  private static Envelope capabilityConfigEnvelope(String capability, ByteString payload) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.CAPABILITY_CONFIG)
        .setEnvironmentId("11111111-1111-4111-8111-111111111111")
        .setCapabilityConfig(
            CapabilityConfig.newBuilder()
                .setCapability(capability)
                .setVersion(Long.MAX_VALUE)
                .setPayload(payload)
                .build())
        .build();
  }

  private static DaemonConfigDTO basic() {
    DaemonConfigDTO config = new DaemonConfigDTO();
    return config;
  }

  private static void assertSafe(Runnable action, String field) {
    IllegalArgumentException error = assertThrows(IllegalArgumentException.class, action::run);
    assertTrue(error.getMessage().contains(field), error.getMessage());
    assertFalse(error.getMessage().contains("SECRET"));
    assertNull(error.getCause());
  }
}
