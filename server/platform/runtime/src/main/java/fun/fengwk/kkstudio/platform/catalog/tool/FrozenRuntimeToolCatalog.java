package fun.fengwk.kkstudio.platform.catalog.tool;

import fun.fengwk.kkstudio.harness.contributor.api.ContributorId;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.platform.catalog.dto.ToolProviderDTO;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Read-only tool view frozen from one Harness catalog snapshot. */
public final class FrozenRuntimeToolCatalog implements RuntimeToolCatalog {

  private final HarnessCatalog harnessCatalog;
  private final List<SelectableTool> selectableTools;

  private FrozenRuntimeToolCatalog(
      HarnessCatalog harnessCatalog, List<SelectableTool> selectableTools) {
    this.harnessCatalog = harnessCatalog;
    this.selectableTools = selectableTools;
  }

  public static FrozenRuntimeToolCatalog freeze(
      HarnessCatalog harnessCatalog, Map<ContributorId, ToolProviderDTO> providers) {
    Objects.requireNonNull(harnessCatalog, "harnessCatalog");
    Objects.requireNonNull(providers, "providers");
    List<SelectableTool> selectable = new ArrayList<>();
    for (ToolContribution tool : harnessCatalog.selectableTools()) {
      selectable.add(new SelectableTool(tool, provider(providers, tool.id().contributorId())));
    }
    return new FrozenRuntimeToolCatalog(harnessCatalog, List.copyOf(selectable));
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
    return harnessCatalog.findTool(toolName);
  }
}
