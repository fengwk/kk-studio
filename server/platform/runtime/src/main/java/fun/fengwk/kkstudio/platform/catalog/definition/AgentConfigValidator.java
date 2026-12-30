package fun.fengwk.kkstudio.platform.catalog.definition;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.LocalRuntimeIds;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.harness.tool.ToolContribution;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentEditablePropertiesDTO;
import fun.fengwk.kkstudio.platform.catalog.tool.DirectPluginToolCatalog;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Single structural and tool-catalog validator for Agent import, writes and execution reads.
 *
 * <p>Agent 与 Environment 解耦：环境工具的可用性由每个 branch 的 Environment 选择在执行期决定，配置阶段不对环境工具做环境绑定的过滤。
 */
@Component
public final class AgentConfigValidator {

  private static final String RESOURCE = "agent";
  private final HarnessCatalog harnessCatalog;
  private final DirectPluginToolCatalog directTools;

  public AgentConfigValidator(HarnessCatalog harnessCatalog, DirectPluginToolCatalog directTools) {
    this.harnessCatalog = Objects.requireNonNull(harnessCatalog, "harnessCatalog");
    this.directTools = Objects.requireNonNull(directTools, "directTools");
  }

  /** Parses the flat management contract once and rejects fields owned by the other driver. */
  public AgentConfig from(Long owner, AgentEditablePropertiesDTO properties, boolean hasSkills) {
    return from(Objects.requireNonNull(owner, "owner"), properties, hasSkills, false);
  }

  public AgentConfig fromImport(AgentEditablePropertiesDTO properties, boolean hasSkills) {
    return from(null, properties, hasSkills, true);
  }

  private AgentConfig from(
      @Nullable Long owner,
      AgentEditablePropertiesDTO properties,
      boolean hasSkills,
      boolean importing) {
    if (properties == null) {
      throw DomainException.validation(RESOURCE, "Agent body is required");
    }
    List<String> tools = strings("tools", properties.getTools());
    List<String> launchArgs = strings("launchArgs", properties.getLaunchArgs());
    boolean hasSubagents =
        properties.getSubagentIds() != null && !properties.getSubagentIds().isEmpty();
    String driver = properties.getDriver();
    if ("builtin".equals(driver)) {
      if (properties.getRuntime() != null
          || properties.getModel() != null
          || properties.getEffort() != null
          || properties.getNativeAgent() != null
          || properties.getEnvironmentId() != null
          || !launchArgs.isEmpty()) {
        throw DomainException.validation(
            RESOURCE, "builtin Agent cannot define local runtime fields");
      }
      AgentConfig.Builtin config =
          new AgentConfig.Builtin(
              properties.getDefaultModelId(),
              trim(properties.getSystemPrompt()),
              trim(properties.getVariant()),
              tools);
      validate(config, properties.isUseProjectSkills(), hasSkills, !importing, owner);
      return config;
    }
    if ("local".equals(driver)) {
      if (properties.getDefaultModelId() != null
          || properties.getVariant() != null
          || properties.getSystemPrompt() != null
          || !tools.isEmpty()
          || hasSubagents) {
        throw DomainException.validation(RESOURCE, "local Agent cannot define builtin fields");
      }
      AgentConfig.Local config =
          new AgentConfig.Local(
              properties.getEnvironmentId(),
              properties.getRuntime(),
              trim(properties.getModel()),
              trim(properties.getEffort()),
              trim(properties.getNativeAgent()),
              launchArgs);
      validate(config, properties.isUseProjectSkills(), hasSkills, !importing, null);
      return config;
    }
    throw DomainException.validation(RESOURCE, "driver must be builtin or local");
  }

  public void validateStored(Agent agent) {
    if (!agent.subagentIds().isEmpty() && agent.config() instanceof AgentConfig.Local) {
      throw DomainException.validation(RESOURCE, "local Agent cannot define builtin fields");
    }
    // A shared Agent's Direct tool availability belongs to the execution actor, not the owner.
    validate(agent.config(), agent.useProjectSkills(), !agent.skillIds().isEmpty(), true, null);
  }

  private void validate(
      AgentConfig config,
      boolean useProjectSkills,
      boolean hasSkills,
      boolean requireReferences,
      @Nullable Long selectionOwner) {
    if (config instanceof AgentConfig.Builtin builtin) {
      if (requireReferences && builtin.defaultModelId() == null) {
        throw DomainException.validation(RESOURCE, "defaultModelId is required for builtin Agents");
      }
      if (builtin.defaultModelId() != null && builtin.defaultModelId() <= 0) {
        throw DomainException.validation(RESOURCE, "defaultModelId must be positive");
      }
      if (requireReferences) {
        if (selectionOwner == null) {
          validateToolNames(builtin.tools());
        } else {
          validateAvailableTools(selectionOwner, builtin.tools());
        }
      }
      return;
    }
    if (config instanceof AgentConfig.Local local) {
      if (requireReferences && local.environmentId() == null) {
        throw DomainException.validation(RESOURCE, "environmentId is required for local Agents");
      }
      if (local.environmentId() != null && local.environmentId() <= 0) {
        throw DomainException.validation(RESOURCE, "environmentId must be positive");
      }
      validateLocalRuntime(
          local.runtime(), local.nativeAgent(), local.launchArgs(), hasSkills || useProjectSkills);
      return;
    }
    throw DomainException.validation(RESOURCE, "driver must be builtin or local");
  }

  void validateAvailableTools(Long owner, @Nullable List<String> tools) {
    validateToolNames(tools);
    var available = directTools.select(owner, tools);
    for (String name : tools) {
      if (available.conflicts().contains(name)) {
        throw DomainException.validation(RESOURCE, "ambiguous direct agent tool: " + name);
      }
      if (harnessCatalog.findTool(name).isEmpty() && !available.tools().containsKey(name)) {
        throw DomainException.validation(RESOURCE, "unknown agent tool: " + name);
      }
    }
  }

  private static void validateLocalRuntime(
      @Nullable String runtime,
      @Nullable String nativeAgent,
      List<String> launchArgs,
      boolean usesSkills) {
    if (runtime == null || !LocalRuntimeIds.ALL.contains(runtime)) {
      throw DomainException.validation(RESOURCE, "unsupported local Agent runtime");
    }
    if (nativeAgent != null && !"claude".equals(runtime)) {
      throw DomainException.validation(RESOURCE, "nativeAgent is supported only by claude");
    }
    if (LocalRuntimeIds.NO_LAUNCH_ARGS.contains(runtime) && !launchArgs.isEmpty()) {
      throw DomainException.validation(RESOURCE, runtime + " runtime does not accept launchArgs");
    }
    if (usesSkills && LocalRuntimeIds.NO_SKILLS.contains(runtime)) {
      throw DomainException.validation(
          RESOURCE, runtime + " runtime does not support Agent skills");
    }
  }

  private static List<String> strings(String field, @Nullable List<String> values) {
    if (values == null) {
      return List.of();
    }
    for (String value : values) {
      if (value == null) {
        throw DomainException.validation(RESOURCE, field + " must not contain null items");
      }
    }
    return List.copyOf(values);
  }

  private void validateToolNames(@Nullable List<String> values) {
    if (values == null) {
      throw DomainException.validation(RESOURCE, "agent config tools is required");
    }
    for (String value : values) {
      if (!ToolDescriptor.isValidName(value)) {
        throw DomainException.validation(
            RESOURCE, "agent config tools must contain valid model-visible tool names: " + value);
      }
    }
    for (String toolName : values) {
      ToolContribution contribution = harnessCatalog.findTool(toolName).orElse(null);
      if (contribution != null
          && contribution.definition().visibility() != ToolVisibility.SELECTABLE) {
        throw DomainException.validation(
            RESOURCE, "internal tool cannot be selected by an Agent: " + toolName);
      }
    }
    Set<String> seen = new HashSet<>();
    for (String value : values) {
      if (!seen.add(value)) {
        throw DomainException.validation(
            RESOURCE, "agent config tools must not contain duplicates: " + value);
      }
    }
  }

  private static @Nullable String trim(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    return value.trim();
  }
}
