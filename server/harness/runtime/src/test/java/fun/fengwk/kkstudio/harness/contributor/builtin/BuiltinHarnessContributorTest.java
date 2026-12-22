package fun.fengwk.kkstudio.harness.contributor.builtin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.contributor.api.ContributionId;
import fun.fengwk.kkstudio.harness.contributor.api.ContributorDescriptor;
import fun.fengwk.kkstudio.harness.contributor.api.ContributorId;
import fun.fengwk.kkstudio.harness.contributor.api.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.Tool;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.harness.contributor.api.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.contributor.api.ToolOutcome;
import fun.fengwk.kkstudio.harness.contributor.api.ToolRequirements;
import fun.fengwk.kkstudio.harness.contributor.builtin.compact.CompactTool;
import fun.fengwk.kkstudio.harness.contributor.builtin.environment.EnvironmentCapabilityTool;
import fun.fengwk.kkstudio.harness.contributor.builtin.environment.FileTool;
import fun.fengwk.kkstudio.harness.contributor.builtin.input.AskUserTool;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityDescriptor;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.spi.ResourceReadGateway;
import fun.fengwk.kkstudio.harness.tool.ToolArgumentCanonicalizer;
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
import java.util.stream.Collectors;

/**
 * BuiltinHarnessContributor 的全面目录冻结与完整能力清单测试。
 *
 * <p>验证 exact inventory (12 tools: 5 file + 4 environment + 1 selectable task + 1 ask_user + 1
 * internal compact), visibility/requirements/capability 映射, 稳定模型可见 name 和全局唯一性。
 */
class BuiltinHarnessContributorTest {

  @Test
  void contributorDescriptorMatchesSpecification() {
    BuiltinHarnessContributor contributor =
        new BuiltinHarnessContributor(
            stubFileTools(),
            stubTool("task", ToolRequirements.none()),
            () -> {
              throw new UnsupportedOperationException("job execution not used in this fixture");
            });
    ContributorDescriptor descriptor = contributor.descriptor();

    assertEquals(new ContributorId("builtin"), descriptor.id());
    assertEquals("Built-in", descriptor.name());
    assertEquals("1", descriptor.version());
    assertTrue(descriptor.requires().isEmpty());
  }

  @Test
  void nullConstructorArgumentsAreRejected() {
    assertThrows(
        NullPointerException.class,
        () ->
            new BuiltinHarnessContributor(
                null,
                stubTool("task", ToolRequirements.none()),
                () -> {
                  throw new UnsupportedOperationException("job execution not used in this fixture");
                }));
    assertThrows(
        NullPointerException.class,
        () ->
            new BuiltinHarnessContributor(
                stubFileTools(),
                null,
                () -> {
                  throw new UnsupportedOperationException("job execution not used in this fixture");
                }));
  }

  @Test
  void constructorRejectsIncorrectOrSwappedTools() {
    // 文件工具顺序与名字必须与冻结的 5 项清单一致：把 read 换成别的名字即被拒绝
    List<Tool> wrongFileTools =
        List.of(
            stubTool("other", ToolRequirements.routed()),
            stubTool("write", ToolRequirements.routed()),
            stubTool("edit", ToolRequirements.routed()),
            stubTool("grep", ToolRequirements.routed()),
            stubTool("find", ToolRequirements.routed()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new BuiltinHarnessContributor(
                wrongFileTools,
                stubTool("task", ToolRequirements.none()),
                () -> {
                  throw new UnsupportedOperationException("job execution not used in this fixture");
                }));

    // 文件工具数量不足同样被拒绝
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new BuiltinHarnessContributor(
                List.of(stubTool("read", ToolRequirements.routed())),
                stubTool("task", ToolRequirements.none()),
                () -> {
                  throw new UnsupportedOperationException("job execution not used in this fixture");
                }));

    // 传错 taskTool 名字
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new BuiltinHarnessContributor(
                stubFileTools(),
                stubTool("other", ToolRequirements.none()),
                () -> {
                  throw new UnsupportedOperationException("job execution not used in this fixture");
                }));

    // taskTool descriptor 为 null
    Tool nullDescTask = mock(Tool.class);
    when(nullDescTask.descriptor()).thenReturn(null);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new BuiltinHarnessContributor(
                stubFileTools(),
                nullDescTask,
                () -> {
                  throw new UnsupportedOperationException("job execution not used in this fixture");
                }));
  }

  @Test
  void catalogFreezesExactInventoryOf12ToolsAndAssociatedCapabilities() {
    List<Tool> fileTools = stubFileTools();
    Tool task = stubTool("task", ToolRequirements.none());
    BuiltinHarnessContributor contributor =
        new BuiltinHarnessContributor(
            fileTools,
            task,
            () -> {
              throw new UnsupportedOperationException("job execution not used in this fixture");
            });

    HarnessCatalog catalog = HarnessCatalog.from(List.of(contributor));

    assertEquals(new ContributorId("builtin"), contributor.descriptor().id());

    // Tools inventory: exactly 12 tools（含 1 个人工输入工具与 1 个上下文整理工具）
    List<ToolContribution> tools = catalog.tools();
    assertEquals(14, tools.size(), "exact total 14 tools expected");

    // Selectable tools: 5 file + 4 environment + task + ask_user; compact remains internal.
    List<ToolContribution> selectables = catalog.selectableTools();
    assertEquals(11, selectables.size(), "exact 11 selectable tools expected");

    // 5 个文件工具（SELECTABLE, localName=name；read 为 ROUTED，其余为 REQUIRED）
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

    // 4 个只能在环境执行的工具（SELECTABLE, REQUIRED, EnvironmentCapabilityTool 实例）
    assertEnvironmentTool(
        catalog,
        "shell",
        "environment.shell",
        EnvironmentCapabilityIds.PROCESS_EXEC,
        ToolSideEffect.NON_IDEMPOTENT,
        Duration.ofSeconds(120));
    assertEnvironmentTool(
        catalog,
        "lsp_goto_definition",
        "environment.lsp-goto-definition",
        EnvironmentCapabilityIds.LSP_GOTO_DEFINITION,
        ToolSideEffect.READ_ONLY,
        Duration.ofMinutes(3));
    assertEnvironmentTool(
        catalog,
        "lsp_workspace_symbols",
        "environment.lsp-workspace-symbols",
        EnvironmentCapabilityIds.LSP_WORKSPACE_SYMBOLS,
        ToolSideEffect.READ_ONLY,
        Duration.ofMinutes(3));
    assertEnvironmentTool(
        catalog,
        "lsp_java_decompile",
        "environment.lsp-java-decompile",
        EnvironmentCapabilityIds.LSP_JAVA_DECOMPILE,
        ToolSideEffect.READ_ONLY,
        Duration.ofMinutes(3));

    // task can be enabled explicitly from the Agent configuration.
    assertSelectableTool(catalog, "task", "runtime.task", ToolRequirements.none());
    assertInternalTool(catalog, "compact", "runtime.compact", ToolRequirements.none());

    // 人工输入工具：Runtime 的 provenance 判据是 (contributor=builtin, name=ask_user)，因此身份必须在目录里冻结。
    assertAskUserTool(catalog);
    assertCompactTool(catalog);

    // Ensure all model-visible tool names and ContributionIds are unique
    Set<String> names = new HashSet<>();
    Set<ContributionId> contributionIds = new HashSet<>();
    for (ToolContribution toolContribution : tools) {
      assertTrue(names.add(toolContribution.definition().descriptor().name()));
      assertTrue(contributionIds.add(toolContribution.id()));
    }
  }

  /**
   * 验证内置 contributor 的模型工具面恰好是 5 个文件工具加 4 个环境专用工具。
   *
   * <p>文件工具按每次调用的路径在平台资源读取与 BoundEnvironment 之间路由。
   */
  @Test
  void builtinToolsAreExactlyTheFiveFileToolsPlusFourHostCapabilities() {
    List<Tool> fileTools = stubFileTools();
    Tool task = stubTool("task", ToolRequirements.none());
    BuiltinHarnessContributor contributor =
        new BuiltinHarnessContributor(
            fileTools,
            task,
            () -> {
              throw new UnsupportedOperationException("job execution not used in this fixture");
            });

    HarnessCatalog catalog = HarnessCatalog.from(List.of(contributor));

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

    assertEquals(4, envTools.size(), "Environment capability backed tools count must be exactly 4");

    Set<EnvironmentCapabilityId> registeredCapabilityIds =
        envTools.stream().map(tool -> tool.capability().id()).collect(Collectors.toSet());

    assertEquals(expectedHostCapabilityIds, registeredCapabilityIds);

    // 2. 文件工具的模型可见 name 集合恰好是五个文件工具
    Set<String> expectedFileToolNames = Set.of("read", "write", "edit", "grep", "find");
    Set<String> registeredFileToolNames =
        catalog.tools().stream()
            .filter(t -> t.tool() instanceof FileTool)
            .map(t -> t.definition().descriptor().name())
            .collect(Collectors.toSet());

    assertEquals(expectedFileToolNames, registeredFileToolNames);

    // 3. 两类工具合起来是 9 个带宿主能力语义的工具（5 + 4）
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
    Set<String> registeredToolNames =
        catalog.tools().stream()
            .filter(
                t -> t.tool() instanceof EnvironmentCapabilityTool || t.tool() instanceof FileTool)
            .map(t -> t.definition().descriptor().name())
            .collect(Collectors.toSet());

    assertEquals(expectedToolNames, registeredToolNames);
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
    assertEquals(new ContributionId(new ContributorId("builtin"), toolName), tool.id());
    assertEquals(expectedRequirements, tool.requirements());
    assertEquals(
        expectedRequirements.environmentSupport(), tool.requirements().environmentSupport());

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
      // read 的模型提示词必须声明平台共享文件资源。
      assertTrue(descriptor.description().contains("resource://files/<uuid>"));
    }
  }

  private static void assertEnvironmentTool(
      HarnessCatalog catalog,
      String toolName,
      String localName,
      EnvironmentCapabilityId capabilityId,
      ToolSideEffect sideEffect,
      Duration defaultTimeout) {
    ToolContribution tool = catalog.findTool(toolName).orElseThrow();
    assertEquals(ToolVisibility.SELECTABLE, tool.definition().visibility());
    assertEquals(new ContributionId(new ContributorId("builtin"), localName), tool.id());
    assertEquals(ToolRequirements.environment(), tool.requirements());
    assertEquals(EnvironmentSupport.REQUIRED, tool.requirements().environmentSupport());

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
    }

    if (!"shell".equals(toolName)) {
      assertEquals(
          ToolArgumentCanonicalizer.modelSchema(toolName, capability.inputSchema()),
          descriptor.inputSchema());
    }
    assertEquals(capability.defaultTimeout(), descriptor.defaultTimeout());
    assertEquals(capability, envCapabilityTool.capability());

    // Lookup by model-visible name and ContributionId
  }

  private static void assertSelectableTool(
      HarnessCatalog catalog,
      String toolName,
      String localName,
      ToolRequirements expectedRequirements) {
    ToolContribution tool = catalog.findTool(toolName).orElseThrow();
    assertEquals(ToolVisibility.SELECTABLE, tool.definition().visibility());
    assertEquals(new ContributionId(new ContributorId("builtin"), localName), tool.id());
    assertEquals(expectedRequirements, tool.requirements());
  }

  private static void assertInternalTool(
      HarnessCatalog catalog,
      String toolName,
      String localName,
      ToolRequirements expectedRequirements) {
    ToolContribution tool = catalog.findTool(toolName).orElseThrow();
    assertEquals(ToolVisibility.INTERNAL, tool.definition().visibility());
    assertEquals(new ContributionId(new ContributorId("builtin"), localName), tool.id());
    assertEquals(expectedRequirements, tool.requirements());
  }

  /** {@code compact}：只排队，不执行；稳定身份 + NONE requirements + READ_ONLY 且没有执行 deadline。 */
  private static void assertCompactTool(HarnessCatalog catalog) {
    ToolContribution tool = catalog.findTool("compact").orElseThrow();
    assertEquals(ToolVisibility.INTERNAL, tool.definition().visibility());
    assertEquals(new ContributionId(new ContributorId("builtin"), "runtime.compact"), tool.id());
    assertEquals(ToolRequirements.none(), tool.requirements());
    assertInstanceOf(CompactTool.class, tool.tool());

    ToolDescriptor descriptor = tool.definition().descriptor();
    assertEquals("compact", descriptor.name());
    assertEquals("compact", descriptor.rendererKey());
    assertEquals(ToolSideEffect.READ_ONLY, descriptor.sideEffect());
    assertEquals(Duration.ZERO, descriptor.defaultTimeout());
    assertFalse(descriptor.description().isBlank());
    assertTrue(descriptor.inputSchema().properties().isEmpty());
  }

  /** 人工输入工具：稳定身份 + NONE requirements + READ_ONLY 且没有执行 deadline（真正的等待由 Runtime 冻结）。 */
  private static void assertAskUserTool(HarnessCatalog catalog) {
    ToolContribution tool = catalog.findTool("ask_user").orElseThrow();
    assertEquals(ToolVisibility.SELECTABLE, tool.definition().visibility());
    assertEquals(new ContributionId(new ContributorId("builtin"), "ask-user"), tool.id());
    assertEquals(ToolRequirements.none(), tool.requirements());
    assertInstanceOf(AskUserTool.class, tool.tool());

    ToolDescriptor descriptor = tool.definition().descriptor();
    assertEquals("ask_user", descriptor.name());
    assertEquals("ask_user", descriptor.rendererKey());
    assertEquals(ToolSideEffect.READ_ONLY, descriptor.sideEffect());
    assertEquals(Duration.ZERO, descriptor.defaultTimeout());
    assertFalse(descriptor.description().isBlank());
  }

  /**
   * bash 提示词必须描述宿主配置的 shell（{@code bash -lc <command>}），不得残留未渲染的模板占位符。
   *
   * <p>提示词中的占位符必须完全渲染，不得以字面量进入模型指令。
   */
  @Test
  void shellPromptDescribesConfiguredShellWithoutTemplatePlaceholders() {
    HarnessCatalog catalog =
        HarnessCatalog.from(
            List.of(
                new BuiltinHarnessContributor(
                    stubFileTools(),
                    stubTool("task", ToolRequirements.none()),
                    () -> {
                      throw new UnsupportedOperationException(
                          "job execution not used in this fixture");
                    })));

    String description =
        catalog.findTool("shell").orElseThrow().definition().descriptor().description();

    assertFalse(description.contains("${"), "环境工具提示词不得残留占位符：" + description);
    assertTrue(description.contains("`bash -lc`"), description);
    assertTrue(description.contains("configured shell"), description);
  }

  /** 五个真实 FileTool：名字、顺序与 capability 绑定必须与 Contributor 冻结的清单一致。 */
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
        return new ToolOutcome(new ToolResult(request.call().id(), List.of(), false, "{}"));
      }
    };
  }
}
