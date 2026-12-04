package fun.fengwk.kkstudio.platform.catalog.tool;

import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.contributor.api.ContributorId;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.platform.catalog.dto.ToolProviderDTO;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogSnapshot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runtime tool catalog source that leases the current Plugin catalog snapshot. */
public final class PluginRuntimeToolCatalogSource implements RuntimeToolCatalogSource {

  private final PluginCatalogRuntime runtime;

  public PluginRuntimeToolCatalogSource(PluginCatalogRuntime runtime) {
    this.runtime = Objects.requireNonNull(runtime, "runtime");
  }

  @Override
  public Lease acquire() {
    return open(runtime.acquire());
  }

  /** Releases the acquired runtime lease if freezing its catalog fails. */
  private Lease open(PluginCatalogRuntime.Lease snapshotLease) {
    try {
      return new Lease(snapshotLease);
    } catch (RuntimeException | Error failure) {
      try {
        snapshotLease.close();
      } catch (RuntimeException | Error cleanup) {
        if (cleanup != failure) {
          failure.addSuppressed(cleanup);
        }
      }
      throw failure;
    }
  }

  static final class Lease implements RuntimeToolCatalogSource.Lease {

    private final PluginCatalogRuntime.Lease snapshotLease;
    private final PluginCatalogSnapshot snapshot;
    private final FrozenRuntimeToolCatalog catalog;
    private final AtomicBoolean closed = new AtomicBoolean();

    Lease(PluginCatalogRuntime.Lease snapshotLease) {
      this.snapshotLease = Objects.requireNonNull(snapshotLease, "snapshotLease");
      this.snapshot = snapshotLease.snapshot();
      this.catalog =
          FrozenRuntimeToolCatalog.freeze(snapshot.harnessCatalog(), snapshot.providers());
    }

    @Override
    public HarnessCatalog harnessCatalog() {
      requireOpen();
      return snapshot.harnessCatalog();
    }

    @Override
    public RuntimeToolCatalog catalog() {
      requireOpen();
      return catalog;
    }

    @Override
    public ToolContribution require(ToolBinding binding) {
      requireOpen();
      return FrozenToolBindingVerifier.require(catalog, binding);
    }

    @Override
    public void close() {
      if (closed.compareAndSet(false, true)) {
        snapshotLease.close();
      }
    }

    private void requireOpen() {
      if (closed.get()) {
        throw new IllegalStateException("runtime tool catalog lease is closed");
      }
    }
  }

  /** Read-only tool view frozen from one Harness catalog snapshot. */
  static final class FrozenRuntimeToolCatalog implements RuntimeToolCatalog {

    private final Map<String, ToolContribution> frozenByName;
    private final List<SelectableTool> selectableTools;

    private FrozenRuntimeToolCatalog(
        Map<String, ToolContribution> frozenByName, List<SelectableTool> selectableTools) {
      this.frozenByName = frozenByName;
      this.selectableTools = selectableTools;
    }

    static FrozenRuntimeToolCatalog freeze(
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
}
