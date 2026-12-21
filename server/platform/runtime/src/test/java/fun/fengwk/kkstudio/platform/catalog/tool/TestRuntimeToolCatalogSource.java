package fun.fengwk.kkstudio.platform.catalog.tool;

import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.contributor.api.ContributorId;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.harness.contributor.builtin.BuiltinHarnessContributor;
import fun.fengwk.kkstudio.platform.catalog.dto.ToolProviderDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ToolProviderKind;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/** Fixed catalog source for tests, using the production frozen catalog implementation. */
public final class TestRuntimeToolCatalogSource implements RuntimeToolCatalogSource {

  private final HarnessCatalog harnessCatalog;
  private final RuntimeToolCatalog catalog;
  private final AtomicInteger openLeases = new AtomicInteger();
  private final AtomicInteger closedLeases = new AtomicInteger();

  private TestRuntimeToolCatalogSource(HarnessCatalog harnessCatalog, RuntimeToolCatalog catalog) {
    this.harnessCatalog = Objects.requireNonNull(harnessCatalog, "harnessCatalog");
    this.catalog = Objects.requireNonNull(catalog, "catalog");
  }

  /** Freezes a Harness catalog with inferred providers. */
  public static TestRuntimeToolCatalogSource of(HarnessCatalog harnessCatalog) {
    return of(harnessCatalog, Map.of());
  }

  /** Freezes a Harness catalog with explicit providers overriding inferred providers. */
  public static TestRuntimeToolCatalogSource of(
      HarnessCatalog harnessCatalog, Map<ContributorId, ToolProviderDTO> explicitProviders) {
    Map<ContributorId, ToolProviderDTO> providers = new LinkedHashMap<>(explicitProviders);
    for (ToolContribution tool : harnessCatalog.tools()) {
      ContributorId contributorId = tool.id().contributorId();
      providers.computeIfAbsent(
          contributorId,
          id ->
              new ToolProviderDTO(
                  BuiltinHarnessContributor.ID.equals(id)
                      ? ToolProviderKind.BUILTIN
                      : ToolProviderKind.APP,
                  id.value(),
                  BuiltinHarnessContributor.ID.equals(id)
                      ? BuiltinHarnessContributor.NAME
                      : id.value()));
    }
    return new TestRuntimeToolCatalogSource(
        harnessCatalog, FrozenRuntimeToolCatalog.freeze(harnessCatalog, providers));
  }

  /** Number of leases acquired. */
  public int openLeases() {
    return openLeases.get();
  }

  /** Number of leases released. */
  public int closedLeases() {
    return closedLeases.get();
  }

  @Override
  public Lease acquire() {
    openLeases.incrementAndGet();
    return new Lease();
  }

  private final class Lease implements RuntimeToolCatalogSource.Lease {

    private boolean closed;

    @Override
    public HarnessCatalog harnessCatalog() {
      return harnessCatalog;
    }

    @Override
    public RuntimeToolCatalog catalog() {
      return catalog;
    }

    @Override
    public ToolContribution require(ToolBinding binding) {
      if (closed) {
        throw new IllegalStateException("runtime tool catalog lease is closed");
      }
      return FrozenToolBindingVerifier.require(catalog, binding);
    }

    @Override
    public void close() {
      if (!closed) {
        closed = true;
        closedLeases.incrementAndGet();
      }
    }
  }
}
