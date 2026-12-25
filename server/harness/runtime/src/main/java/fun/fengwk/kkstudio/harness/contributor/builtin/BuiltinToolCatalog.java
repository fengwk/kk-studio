package fun.fengwk.kkstudio.harness.contributor.builtin;

import fun.fengwk.kkstudio.harness.api.job.JobOperations;
import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.api.tool.ToolArgumentCanonicalizer;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.Tool;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.harness.contributor.builtin.environment.EnvironmentCapabilityTool;
import fun.fengwk.kkstudio.harness.contributor.builtin.environment.EnvironmentPrompts;
import fun.fengwk.kkstudio.harness.contributor.builtin.input.AskUserTool;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityDescriptor;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * 生成进程内固定内置工具目录的工厂。
 *
 * <p>集中产出 13 个工具：5 个文件工具、{@code shell}、3 个 LSP 宿主工具、可选择的 {@code task} 工具、{@code ask_user}，以及内部工具
 * {@code job_list} 与 {@code job_cancel}。列表顺序固定，其中可选工具顺序与既有工具目录 HTTP 输出一致。
 */
public final class BuiltinToolCatalog {

  private BuiltinToolCatalog() {}

  public static HarnessCatalog create(
      Tool readTool,
      Tool writeTool,
      Tool editTool,
      Tool grepTool,
      Tool findTool,
      Tool taskTool,
      Supplier<? extends JobOperations> runtime) {
    Objects.requireNonNull(runtime, "runtime");
    List<ToolContribution> tools = new ArrayList<>(13);
    tools.add(ToolContribution.of(new AskUserTool(), ToolVisibility.SELECTABLE));
    tools.add(ToolContribution.of(editTool, ToolVisibility.SELECTABLE));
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
    tools.add(ToolContribution.of(findTool, ToolVisibility.SELECTABLE));
    tools.add(ToolContribution.of(grepTool, ToolVisibility.SELECTABLE));
    tools.add(ToolContribution.of(readTool, ToolVisibility.SELECTABLE));
    tools.add(ToolContribution.of(new JobTool(true, runtime), ToolVisibility.INTERNAL));
    tools.add(ToolContribution.of(new JobTool(false, runtime), ToolVisibility.INTERNAL));
    tools.add(ToolContribution.of(taskTool, ToolVisibility.SELECTABLE));
    tools.add(ToolContribution.of(writeTool, ToolVisibility.SELECTABLE));
    return new HarnessCatalog(tools);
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
