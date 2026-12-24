package fun.fengwk.kkstudio.platform.catalog.definition;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.harness.contributor.builtin.BuiltinHarnessContributor;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalogSource;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 依据 {@link RuntimeToolCatalogSource} 的 current 租用校验可选择工具；subagent 名复用 {@link SubagentNames} 的共享规则。
 *
 * <p>Agent 与 Environment 解耦：环境工具的可用性由每个 branch 的 Environment 选择在执行期决定，配置阶段不对环境工具做环境绑定的过滤。
 */
@Component
public final class AgentConfigValidator {

  private final RuntimeToolCatalogSource toolCatalogSource;

  public AgentConfigValidator(RuntimeToolCatalogSource toolCatalogSource) {
    this.toolCatalogSource = Objects.requireNonNull(toolCatalogSource, "toolCatalogSource");
  }

  public void validate(@Nullable List<String> tools, @Nullable List<String> subagents) {
    validateToolNames(tools);
    validateSubagents(subagents);
  }

  private void validateToolNames(@Nullable List<String> values) {
    if (values == null) {
      throw DomainException.validation("agent", "agent config tools is required");
    }
    for (String value : values) {
      if (!ToolDescriptor.isValidName(value)) {
        throw DomainException.validation(
            "agent", "agent config tools must contain valid model-visible tool names: " + value);
      }
    }
    if (!values.isEmpty()) {
      // 一次租用包住完整校验：存在性与可见性来自同一份目录快照。
      try (RuntimeToolCatalogSource.Lease lease = toolCatalogSource.acquire()) {
        for (String toolName : values) {
          ToolContribution contribution = lease.catalog().findTool(toolName).orElse(null);
          if (contribution == null) {
            throw DomainException.validation("agent", "unknown agent tool: " + toolName);
          }
          if (!BuiltinHarnessContributor.ID.equals(contribution.id().contributorId())) {
            throw DomainException.validation("agent", "tool is not builtin: " + toolName);
          }
          if (contribution.definition().visibility() != ToolVisibility.SELECTABLE) {
            throw DomainException.validation(
                "agent", "internal tool cannot be selected by an Agent: " + toolName);
          }
        }
      }
    }
    Set<String> seen = new HashSet<>();
    for (String value : values) {
      if (!seen.add(value)) {
        throw DomainException.validation(
            "agent", "agent config tools must not contain duplicates: " + value);
      }
    }
  }

  private static void validateSubagents(@Nullable List<String> names) {
    if (names == null) {
      throw DomainException.validation("agent", "agent config subagents is required");
    }
    Set<String> seen = new HashSet<>();
    for (String name : names) {
      try {
        SubagentNames.require(name);
      } catch (IllegalArgumentException error) {
        // 长度与字符集规则由 SubagentNames 单点定义；这里只把失败分类成 domain validation。
        throw DomainException.validation("agent", error.getMessage(), error);
      }
      if (!seen.add(name)) {
        throw DomainException.validation(
            "agent", "agent config subagents must not contain duplicates: " + name);
      }
    }
  }
}
