package fun.fengwk.kkstudio.harness.contributor.builtin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.job.JobOperations;
import fun.fengwk.kkstudio.harness.api.tool.ToolArgumentCanonicalizer;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.Tool;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.harness.contributor.api.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.contributor.api.ToolOutcome;
import fun.fengwk.kkstudio.harness.contributor.api.ToolRequirements;
import fun.fengwk.kkstudio.harness.contributor.builtin.environment.EnvironmentCapabilityTool;
import fun.fengwk.kkstudio.harness.contributor.builtin.environment.FileTool;
import fun.fengwk.kkstudio.harness.contributor.builtin.input.AskUserTool;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityDescriptor;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.spi.ResourceReadGateway;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * {@link BuiltinToolCatalog} 工厂产出的固定目录测试。
 *
 * <p>验证精确 13 个工具清单（5 文件 + 4 环境能力 + task + ask_user + 2 内部 job 工具）、顺序、可见性、环境需求与能力映射。
 */
class BuiltinToolCatalogTest {

  @Test
  void createProducesExactInventoryInFixedOrder() {
    HarnessCatalog catalog = catalog();
    List<ToolContribution> tools = catalog.tools();
    assertEquals(13, tools.size());

    assertEquals(
        List.of(
            "ask_user",
            "edit",
            "lsp_goto_definition",
            "lsp_java_decompile",
            "lsp_workspace_symbols",
            "shell",
            "find",
            "grep",
            "read",
            "job_cancel",
            "job_list",
            "task",
            "write"),
        names(tools));
    assertEquals(
        List.of(
            "ask_user",
            "edit",
            "lsp_goto_definition",
            "lsp_java_decompile",
            "lsp_workspace_symbols",
            "shell",
            "find",
            "grep",
            "read",
            "task",
            "write"),
        names(catalog.selectableTools()));
    assertEquals(11, catalog.selectableTools().size());

    assertFileTool(
        catalog,
        "read",
        EnvironmentCapabilityIds.FS_READ,
        ToolSideEffect.READ_ONLY,
        Duration.ofMinutes(1),
        ToolRequirements.routed());
    assertFileTool(
        catalog,
        "write",
        EnvironmentCapabilityIds.FS_WRITE,
        ToolSideEffect.IDEMPOTENT,
        Duration.ofMinutes(1),
        ToolRequirements.environment());
    assertFileTool(
        catalog,
        "edit",
        EnvironmentCapabilityIds.FS_EDIT,
        ToolSideEffect.NON_IDEMPOTENT,
        Duration.ofMinutes(1),
        ToolRequirements.environment());
    assertFileTool(
        catalog,
        "grep",
        EnvironmentCapabilityIds.FS_GREP,
        ToolSideEffect.READ_ONLY,
        Duration.ofSeconds(15),
        ToolRequirements.environment());
    assertFileTool(
        catalog,
        "find",
        EnvironmentCapabilityIds.FS_FIND_FILES,
        ToolSideEffect.READ_ONLY,
        Duration.ofSeconds(15),
        ToolRequirements.environment());

    assertEnvironmentTool(
        catalog,
        "shell",
        EnvironmentCapabilityIds.PROCESS_EXEC,
        ToolSideEffect.NON_IDEMPOTENT,
        Duration.ofSeconds(120));
    assertEnvironmentTool(
        catalog,
        "lsp_goto_definition",
        EnvironmentCapabilityIds.LSP_GOTO_DEFINITION,
        ToolSideEffect.READ_ONLY,
        Duration.ofMinutes(3));
    assertEnvironmentTool(
        catalog,
        "lsp_workspace_symbols",
        EnvironmentCapabilityIds.LSP_WORKSPACE_SYMBOLS,
        ToolSideEffect.READ_ONLY,
        Duration.ofMinutes(3));
    assertEnvironmentTool(
        catalog,
        "lsp_java_decompile",
        EnvironmentCapabilityIds.LSP_JAVA_DECOMPILE,
        ToolSideEffect.READ_ONLY,
        Duration.ofMinutes(3));

    assertVisibilityAndRequirements(
        catalog, "task", ToolVisibility.SELECTABLE, ToolRequirements.none());
    assertVisibilityAndRequirements(
        catalog, "job_list", ToolVisibility.INTERNAL, ToolRequirements.none());
    assertVisibilityAndRequirements(
        catalog, "job_cancel", ToolVisibility.INTERNAL, ToolRequirements.none());
    assertAskUserTool(catalog);

    Set<String> names = new HashSet<>();
    for (ToolContribution contribution : tools) {
      assertTrue(names.add(contribution.definition().descriptor().name()));
    }
  }

  @Test
  void nullFactoryArgumentsAreRejected() {
    List<Tool> files = stubFileTools();
    Tool task = stubTool("task", ToolRequirements.none());
    assertThrows(
        NullPointerException.class,
        () ->
            BuiltinToolCatalog.create(
                null, files.get(1), files.get(2), files.get(3), files.get(4), task, runtime()));
    assertThrows(
        NullPointerException.class,
        () ->
            BuiltinToolCatalog.create(
                files.get(0),
                files.get(1),
                files.get(2),
                files.get(3),
                files.get(4),
                null,
                runtime()));
    assertThrows(
        NullPointerException.class,
        () ->
            BuiltinToolCatalog.create(
                files.get(0), files.get(1), files.get(2), files.get(3), files.get(4), task, null));
  }

  @Test
  void builtinToolsAreExactlyTheFiveFileToolsPlusFourHostCapabilities() {
    HarnessCatalog catalog = catalog();
    Set<EnvironmentCapabilityId> expectedHostCapabilityIds =
        Set.of(
            EnvironmentCapabilityIds.PROCESS_EXEC,
            EnvironmentCapabilityIds.LSP_GOTO_DEFINITION,
            EnvironmentCapabilityIds.LSP_WORKSPACE_SYMBOLS,
            EnvironmentCapabilityIds.LSP_JAVA_DECOMPILE);

    List<EnvironmentCapabilityTool> envTools =
        catalog.tools().stream()
            .map(ToolContribution::tool)
            .filter(EnvironmentCapabilityTool.class::isInstance)
            .map(EnvironmentCapabilityTool.class::cast)
            .toList();
    assertEquals(4, envTools.size());
    assertEquals(
        expectedHostCapabilityIds,
        envTools.stream().map(tool -> tool.capability().id()).collect(Collectors.toSet()));

    Set<String> expectedFileToolNames = Set.of("read", "write", "edit", "grep", "find");
    assertEquals(
        expectedFileToolNames,
        catalog.tools().stream()
            .filter(t -> t.tool() instanceof FileTool)
            .map(t -> t.definition().descriptor().name())
            .collect(Collectors.toSet()));

    Set<String> expectedToolNames =
        Set.of(
            "read",
            "write",
            "edit",
            "shell",
            "grep",
            "find",
            "lsp_goto_definition",
            "lsp_workspace_symbols",
            "lsp_java_decompile");
    assertEquals(
        expectedToolNames,
        catalog.tools().stream()
            .filter(
                t -> t.tool() instanceof EnvironmentCapabilityTool || t.tool() instanceof FileTool)
            .map(t -> t.definition().descriptor().name())
            .collect(Collectors.toSet()));
  }

  @Test
  void shellPromptDescribesConfiguredShellWithoutTemplatePlaceholders() {
    String description =
        catalog().findTool("shell").orElseThrow().definition().descriptor().description();
    assertFalse(description.contains("${"), "环境工具提示词不得残留占位符：" + description);
    assertTrue(description.contains("`bash -lc`"), description);
    assertTrue(description.contains("configured shell"), description);
  }

  private static HarnessCatalog catalog() {
    List<Tool> files = stubFileTools();
    return BuiltinToolCatalog.create(
        files.get(0),
        files.get(1),
        files.get(2),
        files.get(3),
        files.get(4),
        stubTool("task", ToolRequirements.none()),
        runtime());
  }

  private static Supplier<JobOperations> runtime() {
    return () -> {
      throw new UnsupportedOperationException("job execution not used in this fixture");
    };
  }

  private static List<String> names(List<ToolContribution> tools) {
    return tools.stream().map(t -> t.definition().descriptor().name()).toList();
  }

  private static void assertFileTool(
      HarnessCatalog catalog,
      String toolName,
      EnvironmentCapabilityId capabilityId,
      ToolSideEffect sideEffect,
      Duration defaultTimeout,
      ToolRequirements expectedRequirements) {
    ToolContribution tool = catalog.findTool(toolName).orElseThrow();
    assertEquals(ToolVisibility.SELECTABLE, tool.definition().visibility());
    assertEquals(expectedRequirements, tool.tool().requirements());
    assertInstanceOf(FileTool.class, tool.tool());

    ToolDescriptor descriptor = tool.definition().descriptor();
    assertEquals(toolName, descriptor.name());
    assertEquals(toolName, descriptor.rendererKey());
    assertEquals(sideEffect, descriptor.sideEffect());

    EnvironmentCapabilityDescriptor capability = EnvironmentCapabilityCatalog.require(capabilityId);
    assertEquals(
        ToolArgumentCanonicalizer.modelSchema(toolName, capability.inputSchema()),
        descriptor.inputSchema());
    assertEquals(defaultTimeout, descriptor.defaultTimeout());
    assertFalse(descriptor.description().isBlank());
    assertTrue(descriptor.description().contains("workdir"));
    if ("read".equals(toolName)) {
      assertTrue(descriptor.description().contains("resource://files/<uuid>"));
    }
  }

  private static void assertEnvironmentTool(
      HarnessCatalog catalog,
      String toolName,
      EnvironmentCapabilityId capabilityId,
      ToolSideEffect sideEffect,
      Duration defaultTimeout) {
    ToolContribution tool = catalog.findTool(toolName).orElseThrow();
    assertEquals(ToolVisibility.SELECTABLE, tool.definition().visibility());
    assertEquals(ToolRequirements.environment(), tool.tool().requirements());
    assertEquals(EnvironmentSupport.REQUIRED, tool.tool().requirements().environmentSupport());

    assertInstanceOf(EnvironmentCapabilityTool.class, tool.tool());
    EnvironmentCapabilityTool envCapabilityTool = (EnvironmentCapabilityTool) tool.tool();

    ToolDescriptor descriptor = tool.definition().descriptor();
    assertEquals(toolName, descriptor.name());
    EnvironmentCapabilityDescriptor capability = EnvironmentCapabilityCatalog.require(capabilityId);
    assertEquals(toolName, descriptor.rendererKey());
    assertEquals(sideEffect, descriptor.sideEffect());
    assertEquals(defaultTimeout, descriptor.defaultTimeout());
    assertFalse(descriptor.description().isBlank());
    if ("shell".equals(toolName)) {
      assertTrue(capability.inputSchema().required().contains("workdir"));
      assertFalse(descriptor.inputSchema().required().contains("workdir"));
      assertTrue(descriptor.description().contains("frozen execution directory"));
    } else {
      assertTrue(descriptor.description().contains("workdir"));
      assertTrue(descriptor.inputSchema().properties().containsKey("workdir"));
      assertFalse(descriptor.inputSchema().required().contains("workdir"));
      assertEquals(
          ToolArgumentCanonicalizer.modelSchema(toolName, capability.inputSchema()),
          descriptor.inputSchema());
    }
    assertEquals(capability, envCapabilityTool.capability());
  }

  private static void assertVisibilityAndRequirements(
      HarnessCatalog catalog,
      String toolName,
      ToolVisibility visibility,
      ToolRequirements requirements) {
    ToolContribution tool = catalog.findTool(toolName).orElseThrow();
    assertEquals(visibility, tool.definition().visibility());
    assertEquals(requirements, tool.tool().requirements());
  }

  private static void assertAskUserTool(HarnessCatalog catalog) {
    ToolContribution tool = catalog.findTool("ask_user").orElseThrow();
    assertEquals(ToolVisibility.SELECTABLE, tool.definition().visibility());
    assertEquals(ToolRequirements.none(), tool.tool().requirements());
    assertInstanceOf(AskUserTool.class, tool.tool());

    ToolDescriptor descriptor = tool.definition().descriptor();
    assertEquals("ask_user", descriptor.name());
    assertEquals("ask_user", descriptor.rendererKey());
    assertEquals(ToolSideEffect.READ_ONLY, descriptor.sideEffect());
    assertEquals(Duration.ZERO, descriptor.defaultTimeout());
    assertFalse(descriptor.description().isBlank());
  }

  private static List<Tool> stubFileTools() {
    ResourceReadGateway resourceReadGateway = mock(ResourceReadGateway.class);
    return List.of(
        new FileTool(
            "read",
            FileTool.Operation.READ,
            "read.md",
            EnvironmentCapabilityIds.FS_READ,
            ToolSideEffect.READ_ONLY,
            resourceReadGateway),
        new FileTool(
            "write",
            FileTool.Operation.WRITE,
            "write.md",
            EnvironmentCapabilityIds.FS_WRITE,
            ToolSideEffect.IDEMPOTENT,
            resourceReadGateway),
        new FileTool(
            "edit",
            FileTool.Operation.EDIT,
            "edit.md",
            EnvironmentCapabilityIds.FS_EDIT,
            ToolSideEffect.NON_IDEMPOTENT,
            resourceReadGateway),
        new FileTool(
            "grep",
            FileTool.Operation.GREP,
            "grep.md",
            EnvironmentCapabilityIds.FS_GREP,
            ToolSideEffect.READ_ONLY,
            resourceReadGateway),
        new FileTool(
            "find",
            FileTool.Operation.FIND,
            "find.md",
            EnvironmentCapabilityIds.FS_FIND_FILES,
            ToolSideEffect.READ_ONLY,
            resourceReadGateway));
  }

  private static Tool stubTool(String name, ToolRequirements requirements) {
    ToolDescriptor descriptor =
        new ToolDescriptor(
            name,
            name + " description",
            name,
            new InputSchema(null, Map.of(), Set.of(), false),
            ToolSideEffect.READ_ONLY,
            Duration.ofMinutes(1));
    return new Tool() {
      @Override
      public ToolDescriptor descriptor() {
        return descriptor;
      }

      @Override
      public ToolRequirements requirements() {
        return requirements;
      }

      @Override
      public ToolOutcome execute(ToolExecutionRequest request, Consumer<ToolResult> progress) {
        return new ToolOutcome(new ToolResult("call-1", List.of(), false, "{}"));
      }
    };
  }
}
