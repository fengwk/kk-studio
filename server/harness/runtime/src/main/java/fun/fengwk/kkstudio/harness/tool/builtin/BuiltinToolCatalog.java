package fun.fengwk.kkstudio.harness.tool.builtin;

import fun.fengwk.kkstudio.harness.api.job.JobOperations;
import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.api.tool.ToolArgumentCanonicalizer;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityDescriptor;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.spi.ResourceReadGateway;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.harness.tool.Tool;
import fun.fengwk.kkstudio.harness.tool.ToolContribution;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.harness.tool.builtin.environment.EnvironmentCapabilityTool;
import fun.fengwk.kkstudio.harness.tool.builtin.environment.EnvironmentPrompts;
import fun.fengwk.kkstudio.harness.tool.builtin.environment.FileTool;
import fun.fengwk.kkstudio.harness.tool.builtin.input.AskUserTool;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * 生成进程内固定内置工具目录的工厂。
 *
 * <p>集中产出 13 个工具：5 个文件工具、{@code shell}、3 个 LSP 宿主工具、可选择的 {@code task} 工具、{@code ask_user}，以及内部工具
 * {@code job_list} 与 {@code job_cancel}。列表顺序固定，工具目录 HTTP 接口按它返回可选工具。
 */
public final class BuiltinToolCatalog {

  private BuiltinToolCatalog() {}

  public static HarnessCatalog create(
      ResourceReadGateway resourceReadGateway,
      Tool taskTool,
      Supplier<? extends JobOperations> runtime) {
    Objects.requireNonNull(runtime, "runtime");
    List<ToolContribution> tools = new ArrayList<>(13);
    tools.add(ToolContribution.of(new AskUserTool(), ToolVisibility.SELECTABLE));
    tools.add(fileTool(FileTool.Operation.EDIT, resourceReadGateway));
    tools.add(
        environmentTool(
            BuiltinTools.LSP_GOTO_DEFINITION,
            EnvironmentCapabilityIds.LSP_GOTO_DEFINITION,
            ToolSideEffect.READ_ONLY));
    tools.add(
        environmentTool(
            BuiltinTools.LSP_JAVA_DECOMPILE,
            EnvironmentCapabilityIds.LSP_JAVA_DECOMPILE,
            ToolSideEffect.READ_ONLY));
    tools.add(
        environmentTool(
            BuiltinTools.LSP_WORKSPACE_SYMBOLS,
            EnvironmentCapabilityIds.LSP_WORKSPACE_SYMBOLS,
            ToolSideEffect.READ_ONLY));
    tools.add(
        environmentTool(
            BuiltinTools.SHELL,
            EnvironmentCapabilityIds.PROCESS_EXEC,
            ToolSideEffect.NON_IDEMPOTENT));
    tools.add(fileTool(FileTool.Operation.FIND, resourceReadGateway));
    tools.add(fileTool(FileTool.Operation.GREP, resourceReadGateway));
    tools.add(fileTool(FileTool.Operation.READ, resourceReadGateway));
    tools.add(ToolContribution.of(new JobTool(true, runtime), ToolVisibility.INTERNAL));
    tools.add(ToolContribution.of(new JobTool(false, runtime), ToolVisibility.INTERNAL));
    tools.add(ToolContribution.of(taskTool, ToolVisibility.SELECTABLE));
    tools.add(fileTool(FileTool.Operation.WRITE, resourceReadGateway));
    return new HarnessCatalog(tools);
  }

  private static ToolContribution fileTool(
      FileTool.Operation operation, ResourceReadGateway resourceReadGateway) {
    return ToolContribution.of(
        new FileTool(operation, resourceReadGateway), ToolVisibility.SELECTABLE);
  }

  private static ToolContribution environmentTool(
      String toolName, EnvironmentCapabilityId capabilityId, ToolSideEffect sideEffect) {
    EnvironmentCapabilityDescriptor capability = EnvironmentCapabilityCatalog.require(capabilityId);
    ToolDescriptor descriptor =
        new ToolDescriptor(
            toolName,
            EnvironmentPrompts.load(toolName + ".md"),
            toolName,
            ToolArgumentCanonicalizer.modelSchema(toolName, capability.inputSchema()),
            sideEffect,
            capability.defaultTimeout());
    return ToolContribution.of(
        new EnvironmentCapabilityTool(descriptor, capability), ToolVisibility.SELECTABLE);
  }
}
