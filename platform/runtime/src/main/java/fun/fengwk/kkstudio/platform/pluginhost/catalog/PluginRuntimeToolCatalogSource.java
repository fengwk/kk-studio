package fun.fengwk.kkstudio.platform.pluginhost.catalog;

import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.platform.catalog.tool.FrozenRuntimeToolCatalog;
import fun.fengwk.kkstudio.platform.catalog.tool.FrozenToolBindingVerifier;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalog;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalogSource;

import java.util.Objects;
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
}
