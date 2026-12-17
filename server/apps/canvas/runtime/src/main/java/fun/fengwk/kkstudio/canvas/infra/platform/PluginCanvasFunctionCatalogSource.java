package fun.fengwk.kkstudio.canvas.infra.platform;

import fun.fengwk.kkstudio.canvas.function.CanvasFunctionBinding;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Canvas Function 目录的生产实现：每次租用钉住 {@link PluginCatalogRuntime} 的当前快照，并读取其中已冻结的 {@link
 * PluginCanvasFunctionCatalog} 目录。
 *
 * <p>每个 {@link Lease} 固定当前函数目录，租用期间其中的 adapter 实例不会被关闭；执行时通过 {@link
 * Lease#require(CanvasFunctionBinding)} 取回定义一致的注册项。
 */
public final class PluginCanvasFunctionCatalogSource {

  private final PluginCatalogRuntime runtime;

  public PluginCanvasFunctionCatalogSource(PluginCatalogRuntime runtime) {
    this.runtime = Objects.requireNonNull(runtime, "runtime");
  }

  /** 租用宿主目录；仅用于内置功能等不依赖用户插件配置的路径。 */
  public Lease acquire() {
    return new SnapshotLease(runtime.acquire());
  }

  /** 租用当前用户的插件目录与宿主目录。 */
  public Lease acquire(UUID ownerUserId) {
    return new SnapshotLease(runtime.acquire(Objects.requireNonNull(ownerUserId, "ownerUserId")));
  }

  /** 执行只租用冻结的插件；内置函数也必须有 Actor，但不需要用户插件实例。 */
  public Lease acquire(UUID actorUserId, String pluginId) {
    Objects.requireNonNull(actorUserId, "actorUserId");
    return new SnapshotLease(
        pluginId == null ? runtime.acquire() : runtime.acquire(actorUserId, pluginId));
  }

  /** 一次目录租用；{@link #close()} 不抛受检异常。 */
  public interface Lease extends AutoCloseable {

    /** 本次租用的目录。 */
    CanvasFunctionCatalog catalog();

    /** 冻结该注册项的插件归属和配置代次。 */
    CanvasFunctionBinding bind(CanvasFunctionCatalog.RegisteredFunction registered);

    /**
     * 取回与绑定定义一致的注册项。
     *
     * @throws IllegalStateException 函数已不存在或定义已变化
     */
    CanvasFunctionCatalog.RegisteredFunction require(CanvasFunctionBinding binding);

    @Override
    void close();
  }

  private static final class SnapshotLease implements Lease {

    private final PluginCatalogRuntime.Lease lease;
    private final AtomicBoolean closed = new AtomicBoolean();

    private SnapshotLease(PluginCatalogRuntime.Lease lease) {
      this.lease = lease;
    }

    @Override
    public CanvasFunctionCatalog catalog() {
      requireOpen();
      return PluginCanvasFunctionCatalog.of(lease.snapshot()).catalog();
    }

    @Override
    public CanvasFunctionBinding bind(CanvasFunctionCatalog.RegisteredFunction registered) {
      requireOpen();
      var snapshot = lease.snapshot();
      var catalog = PluginCanvasFunctionCatalog.of(snapshot);
      for (var plugin : snapshot.configuredPlugins()) {
        String pluginId = plugin.descriptor().pluginId();
        if (catalog.functionNames(pluginId).contains(registered.function().name())) {
          var config = plugin.config();
          // 第一份保存配置可能与默认配置同版本：仅对普通配置值取指纹，不保存凭据。
          return new CanvasFunctionBinding(
              registered.function(), pluginId, config.revision(), Sha256.hex(config.valuesJson()));
        }
      }
      return new CanvasFunctionBinding(registered.function());
    }

    @Override
    public CanvasFunctionCatalog.RegisteredFunction require(CanvasFunctionBinding binding) {
      Objects.requireNonNull(binding, "binding");
      CanvasFunctionCatalog.RegisteredFunction registered =
          catalog()
              .find(binding.definition().name())
              .orElseThrow(
                  () -> new IllegalStateException("Canvas Function is no longer available"));
      if (!bind(registered).equals(binding)) {
        throw new IllegalStateException("Canvas Function binding changed");
      }
      return registered;
    }

    @Override
    public void close() {
      if (closed.compareAndSet(false, true)) {
        lease.close();
      }
    }

    private void requireOpen() {
      if (closed.get()) {
        throw new IllegalStateException("canvas function catalog lease is closed");
      }
    }
  }
}
