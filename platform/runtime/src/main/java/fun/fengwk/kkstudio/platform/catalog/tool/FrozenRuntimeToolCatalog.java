package fun.fengwk.kkstudio.platform.catalog.tool;

import fun.fengwk.kkstudio.harness.contributor.api.ContributorId;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.platform.catalog.dto.ToolProviderDTO;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Read-only tool view frozen from one Harness catalog snapshot. */
public final class FrozenRuntimeToolCatalog implements RuntimeToolCatalog {

  private final Map<String, ToolContribution> frozenByName;
  private final List<SelectableTool> selectableTools;

  private FrozenRuntimeToolCatalog(
      Map<String, ToolContribution> frozenByName, List<SelectableTool> selectableTools) {
    this.frozenByName = frozenByName;
    this.selectableTools = selectableTools;
  }

  public static FrozenRuntimeToolCatalog freeze(
      HarnessCatalog harnessCatalog, Map<ContributorId, ToolProviderDTO> providers) {
    Objects.requireNonNull(harnessCatalog, "harnessCatalog");
    Objects.requireNonNull(providers, "providers");
    Map<String, ToolContribution> frozen = new LinkedHashMap<>();
    for (ToolContribution tool : harnessCatalog.tools()) {
      frozen.put(tool.definition().descriptor().name(), tool);
    }
    List<SelectableTool> selectable = new ArrayList<>();
    for (ToolContribution tool : harnessCatalog.selectableTools()) {
      selectable.add(new SelectableTool(tool, provider(providers, tool.id().contributorId())));
    }
    return new FrozenRuntimeToolCatalog(Map.copyOf(frozen), List.copyOf(selectable));
  }

  private static ToolProviderDTO provider(
      Map<ContributorId, ToolProviderDTO> providers, ContributorId contributorId) {
    ToolProviderDTO provider = providers.get(contributorId);
    if (provider == null) {
      throw new IllegalStateException("contributor has no provider: " + contributorId);
    }
    return provider;
  }

  @Override
  public List<SelectableTool> selectableTools() {
    return selectableTools;
  }

  @Override
  public Optional<ToolContribution> findTool(String toolName) {
    Objects.requireNonNull(toolName, "toolName");
    return Optional.ofNullable(frozenByName.get(toolName));
  }
}
