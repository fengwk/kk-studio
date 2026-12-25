package fun.fengwk.kkstudio.harness.api.tool;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.schema.BooleanSchema;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.IntegerSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.spi.driver.ToolDeclarationPlanner;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** pi-base docs/tools/{read,write,edit,grep,find,lsp-*}.zh-CN.md 的路径与参数容错契约。 */
class ToolArgumentCanonicalizerTest {
  private ToolBinding binding(String tool, String owner) {
    var schema =
        new InputSchema(
            "arguments",
            Map.of(
                "path",
                new StringSchema("path"),
                "target",
                new StringSchema("target"),
                "workdir",
                new StringSchema("workdir"),
                "limit",
                new IntegerSchema("limit"),
                "timeout_seconds",
                new IntegerSchema("timeout")),
            Set.of(),
            false);
    return new ToolBinding(
        new AgentToolDefinition(
            new ToolDescriptor(
                tool, "tool", tool, schema, ToolSideEffect.READ_ONLY, Duration.ofSeconds(10)),
            ToolVisibility.SELECTABLE),
        new ContributorBinding(owner, "files"),
        EnvironmentSupport.REQUIRED,
        EnvironmentId.parse("11111111-1111-1111-1111-111111111111"),
        "dev",
        "/repo/src");
  }

  private ToolCall canonicalize(String tool, String json) {
    return ToolArgumentCanonicalizer.canonicalize(
        new ToolCall("call", tool, json), binding(tool, "builtin"));
  }

  @Test
  void rejectsRemovedSearchGlobField() {
    for (String tool : List.of("grep", "find")) {
      assertThrows(IllegalArgumentException.class, () -> canonicalize(tool, "{\"glob\":\"*.ts\"}"));
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "read",
        "write",
        "edit",
        "grep",
        "find",
        "lsp_goto_definition",
        "lsp_workspace_symbols",
        "lsp_java_decompile"
      })
  void resolvesEveryToolWithoutChangingHistoryAndIsIdempotent(String name) {
    ToolCall raw =
        new ToolCall(
            "call",
            name,
            "{\"filePath\":\"a/../../secret\",\"workdir\":\"../lib\",\"limit\":\"200\"}");
    ToolBinding binding = binding(name, "builtin");
    ToolCall result = ToolArgumentCanonicalizer.canonicalize(raw, binding);
    assertEquals("/repo/secret", JsonValues.readTree(result.argumentsJson()).path("path").asText());
    assertFalse(JsonValues.readTree(result.argumentsJson()).has("workdir"));
    assertEquals(200, JsonValues.readTree(result.argumentsJson()).path("limit").asInt());
    assertEquals(result, ToolArgumentCanonicalizer.canonicalize(result, binding));
    assertTrue(raw.argumentsJson().contains("filePath"));
    var declaration = new ToolDeclarationPlanner().plan(raw, List.of(binding));
    assertTrue(declaration.valid());
    assertEquals(raw, declaration.call());
  }

  @ParameterizedTest
  @ValueSource(strings = {"file", "filePath", "file_path"})
  void acceptsExactlyOneAlias(String alias) {
    assertEquals(
        "/repo/src/a",
        JsonValues.readTree(canonicalize("read", "{\"" + alias + "\":\"a\"}").argumentsJson())
            .path("path")
            .asText());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"file\":\"a\",\"file_path\":\"a\"}",
        "{\"path\":\"a\",\"file\":\"a\"}",
        "{\"unknown\":1}",
        "{\"limit\":\"1.2\"}",
        "{\"path\":\"C:foo\"}",
        "{\"path\":\"\\\\foo\"}",
        "{\"path\":\"\"}",
        "{\"path\":\"a\\u0000b\"}"
      })
  void rejectsAmbiguityUnknownFieldsAndInvalidPaths(String json) {
    assertThrows(IllegalArgumentException.class, () -> canonicalize("read", json));
    var declaration =
        new ToolDeclarationPlanner()
            .plan(new ToolCall("invalid", "read", json), List.of(binding("read", "builtin")));
    assertFalse(declaration.valid());
    assertEquals(ToolDeclarationPlanner.INVALID_TOOL_ARGUMENTS, declaration.error().kind());
    assertTrue(declaration.error().message().contains("Correct the arguments"));
  }

  @Test
  void defaultsSearchRootAndRetainsShellWorkdir() {
    assertEquals(
        "/repo/src",
        JsonValues.readTree(canonicalize("grep", "{}").argumentsJson()).path("path").asText());
    assertEquals(
        "/repo/src",
        JsonValues.readTree(canonicalize("find", "{}").argumentsJson()).path("path").asText());
    ToolCall shell = canonicalize("shell", "{\"workdir\":\"..\"}");
    assertEquals("/repo", JsonValues.readTree(shell.argumentsJson()).path("workdir").asText());
    assertEquals(shell, ToolArgumentCanonicalizer.canonicalize(shell, binding("shell", "builtin")));
  }

  @Test
  void normalizesBackgroundShellDefaultsTitleAndTimeout() {
    var properties =
        new LinkedHashMap<>(binding("shell", "builtin").descriptor().inputSchema().properties());
    properties.put("command", new StringSchema("command"));
    properties.put("timeout_seconds", new IntegerSchema("timeout"));
    var base = binding("shell", "builtin");
    var shell =
        new ToolBinding(
            new AgentToolDefinition(
                new ToolDescriptor(
                    "shell",
                    "shell",
                    "shell",
                    new InputSchema("shell", properties, Set.of("command"), false),
                    ToolSideEffect.READ_ONLY,
                    Duration.ofSeconds(120)),
                ToolVisibility.SELECTABLE),
            base.contributor(),
            base.environmentSupport(),
            base.environmentId(),
            base.environmentName(),
            base.workdir());
    var result =
        ToolArgumentCanonicalizer.canonicalize(
            new ToolCall(
                "call", "shell", "{\"command\":\"\\n  echo hello\\ntrue\",\"background\":true}"),
            shell);
    var args = JsonValues.readTree(result.argumentsJson());
    assertEquals(1800, args.path("timeout_seconds").asInt());
    assertEquals("echo hello", args.path("title").asText());
    assertEquals(result, ToolArgumentCanonicalizer.canonicalize(result, shell));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolArgumentCanonicalizer.canonicalize(
                new ToolCall(
                    "call",
                    "shell",
                    "{\"command\":\"true\",\"background\":true,\"title\":\""
                        + "x".repeat(201)
                        + "\"}"),
                shell));
    assertEquals(
        86400,
        JsonValues.readTree(
                ToolArgumentCanonicalizer.canonicalize(
                        new ToolCall(
                            "call", "shell", "{\"command\":\"true\",\"timeout_seconds\":86400}"),
                        shell)
                    .argumentsJson())
            .path("timeout_seconds")
            .asInt());
    var foreground =
        JsonValues.readTree(
            ToolArgumentCanonicalizer.canonicalize(
                    new ToolCall("call", "shell", "{\"command\":\"true\",\"title\":\"ignored\"}"),
                    shell)
                .argumentsJson());
    assertFalse(foreground.has("title"));
    assertEquals(120, foreground.path("timeout_seconds").asInt());
  }

  @Test
  void boundsDerivedAndExplicitTitlesByCodePointsWithoutSplittingSurrogates() {
    var properties =
        new LinkedHashMap<>(binding("shell", "builtin").descriptor().inputSchema().properties());
    properties.put("command", new StringSchema("command"));
    properties.put("timeout_seconds", new IntegerSchema("timeout"));
    var base = binding("shell", "builtin");
    var shell =
        new ToolBinding(
            new AgentToolDefinition(
                new ToolDescriptor(
                    "shell",
                    "shell",
                    "shell",
                    new InputSchema("shell", properties, Set.of("command"), false),
                    ToolSideEffect.READ_ONLY,
                    Duration.ofSeconds(120)),
                ToolVisibility.SELECTABLE),
            base.contributor(),
            base.environmentSupport(),
            base.environmentId(),
            base.environmentName(),
            base.workdir());
    var derived =
        JsonValues.readTree(
            ToolArgumentCanonicalizer.canonicalize(
                    new ToolCall(
                        "call",
                        "shell",
                        "{\"command\":\""
                            + "a".repeat(199)
                            + "\uD83D\uDE00\uD83D\uDE00\",\"background\":true}"),
                    shell)
                .argumentsJson());
    assertEquals("a".repeat(199) + "\uD83D\uDE00", derived.path("title").asText());
    var explicit =
        JsonValues.readTree(
            ToolArgumentCanonicalizer.canonicalize(
                    new ToolCall(
                        "call",
                        "shell",
                        HarnessJson.STRICT
                            .createObjectNode()
                            .put("command", "true")
                            .put("background", true)
                            .put("title", "\uD83D\uDE00".repeat(200))
                            .toString()),
                    shell)
                .argumentsJson());
    assertEquals("\uD83D\uDE00".repeat(200), explicit.path("title").asText());
  }

  @Test
  void rejectsNulInShellAndTaskArgumentsAsInvalidToolArguments() {
    var shellSchema =
        new InputSchema(
            "shell",
            Map.of(
                "command", new StringSchema("command"),
                "title", new StringSchema("title"),
                "background", new BooleanSchema("background")),
            Set.of("command"),
            false);
    ToolBinding shell =
        new ToolBinding(
            new AgentToolDefinition(
                new ToolDescriptor(
                    "shell",
                    "shell",
                    "shell",
                    shellSchema,
                    ToolSideEffect.READ_ONLY,
                    Duration.ofSeconds(120)),
                ToolVisibility.SELECTABLE),
            new ContributorBinding("builtin", "shell"),
            EnvironmentSupport.REQUIRED,
            EnvironmentId.parse("11111111-1111-1111-1111-111111111111"),
            "dev",
            "/repo/src");

    String shellArgs =
        HarnessJson.STRICT
            .createObjectNode()
            .put("command", "echo\u0000x")
            .put("background", true)
            .toString();
    var shellDeclaration =
        new ToolDeclarationPlanner()
            .plan(new ToolCall("shell-call", "shell", shellArgs), List.of(shell));
    assertFalse(shellDeclaration.valid());
    assertEquals(ToolDeclarationPlanner.INVALID_TOOL_ARGUMENTS, shellDeclaration.error().kind());
    assertTrue(shellDeclaration.error().message().contains("$.command must not contain NUL"));
    assertTrue(shellDeclaration.error().message().contains("Correct the arguments"));

    var taskSchema =
        new InputSchema(
            "task",
            Map.of(
                "title", new StringSchema("title"),
                "subagent_type", new StringSchema("subagent_type"),
                "prompt", new StringSchema("prompt")),
            Set.of("title", "subagent_type", "prompt"),
            false);
    ToolBinding task =
        new ToolBinding(
            new AgentToolDefinition(
                new ToolDescriptor(
                    "task", "task", "task", taskSchema, ToolSideEffect.READ_ONLY, Duration.ZERO),
                ToolVisibility.SELECTABLE),
            new ContributorBinding("builtin", "subagent"),
            EnvironmentSupport.NONE,
            null,
            null,
            null);
    String taskArgs =
        HarnessJson.STRICT
            .createObjectNode()
            .put("title", "t")
            .put("subagent_type", "worker")
            .put("prompt", "p\u0000q")
            .toString();
    var taskDeclaration =
        new ToolDeclarationPlanner()
            .plan(new ToolCall("task-call", "task", taskArgs), List.of(task));
    assertFalse(taskDeclaration.valid());
    assertEquals(ToolDeclarationPlanner.INVALID_TOOL_ARGUMENTS, taskDeclaration.error().kind());
    assertTrue(taskDeclaration.error().message().contains("$.prompt must not contain NUL"));

    String cleanTaskArgs =
        HarnessJson.STRICT
            .createObjectNode()
            .put("title", "t")
            .put("subagent_type", "worker")
            .put("prompt", "clean")
            .toString();
    assertTrue(
        new ToolDeclarationPlanner()
            .plan(new ToolCall("task-clean", "task", cleanTaskArgs), List.of(task))
            .valid());
  }

  @Test
  void preservesUrisAndPluginPaths() {
    assertEquals(
        "resource://files/id",
        JsonValues.readTree(
                canonicalize("read", "{\"path\":\"resource://files/id\"}").argumentsJson())
            .path("path")
            .asText());
    assertEquals(
        "jdt://contents/id",
        JsonValues.readTree(
                canonicalize(
                        "lsp_java_decompile",
                        "{\"path\":\"a.java\",\"target\":\"jdt://contents/id\"}")
                    .argumentsJson())
            .path("target")
            .asText());
    ToolCall plugin = new ToolCall("call", "read", "{\"path\":\"relative\"}");
    assertEquals(plugin, ToolArgumentCanonicalizer.canonicalize(plugin, binding("read", "plugin")));
  }
}
