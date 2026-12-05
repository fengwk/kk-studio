package fun.fengwk.kkstudio.platform.catalog.definition;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.harness.contributor.builtin.BuiltinHarnessContributor;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalogSource;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 依据 {@link RuntimeToolCatalogSource} 的 current 租用校验可选择工具；Skill 名只校验格式，不检查其是否存在，subagent 名复用 {@link
 * SubagentNames} 的共享规则。
 *
 * <p>Agent 与 Environment 解耦：环境工具的可用性由每个 branch 的 Environment 选择在执行期决定，配置阶段不对环境工具做环境绑定的过滤。
 */
@Component
public final class AgentConfigValidator {

  private final RuntimeToolCatalogSource toolCatalogSource;

  public AgentConfigValidator(RuntimeToolCatalogSource toolCatalogSource) {
    this.toolCatalogSource = Objects.requireNonNull(toolCatalogSource, "toolCatalogSource");
  }

  public void validate(AgentConfigDTO config) {
    Objects.requireNonNull(config, "config");
    validateToolNames(config.getTools());
    validateSkills(config.getSkills());
    validateSubagents(config.getSubagents());
  }

  private void validateToolNames(List<String> values) {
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

  private static void validateSkills(List<String> skills) {
    if (skills == null) {
      throw DomainException.validation("agent", "agent config skills is required");
    }
    Set<String> seen = new HashSet<>();
    for (String skill : skills) {
      try {
        AgentSkillNames.require(skill);
      } catch (IllegalArgumentException error) {
        throw DomainException.validation(
            "agent", "agent config skills must contain canonical names: " + skill, error);
      }
      if (!seen.add(skill)) {
        throw DomainException.validation(
            "agent", "agent config skills must not contain duplicates: " + skill);
      }
    }
  }

  private static void validateSubagents(List<String> names) {
    for (String name : names) {
      try {
        SubagentNames.require(name);
      } catch (IllegalArgumentException error) {
        // 长度与字符集规则由 SubagentNames 单点定义；这里只把失败分类成 domain validation。
        throw DomainException.validation("agent", error.getMessage(), error);
      }
    }
  }
}
