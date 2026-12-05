package fun.fengwk.kkstudio.platform.pluginhost.credential;

import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.credential.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.credential.PluginCredentialStore;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** 把宿主唯一的 {@link PluginCredentialStore} 收窄成单个 Plugin 的访问视图：没有 pluginId 参数，拒绝别的 Plugin 的快照。 */
public final class ScopedPluginCredentialAccess implements PluginCredentialAccess {

  private final UUID ownerUserId;
  private final String pluginId;
  private final UUID generation;
  private final PluginCredentialStore store;
  private final Supplier<PluginCredentialSnapshot> resolve;

  public ScopedPluginCredentialAccess(
      UUID ownerUserId,
      String pluginId,
      UUID generation,
      PluginCredentialStore store,
      Supplier<PluginCredentialSnapshot> resolve) {
    this.ownerUserId = Objects.requireNonNull(ownerUserId, "ownerUserId");
    this.pluginId = Objects.requireNonNull(pluginId, "pluginId");
    this.generation = generation;
    this.store = Objects.requireNonNull(store, "store");
    this.resolve = Objects.requireNonNull(resolve, "resolve");
  }

  @Override
  public PluginCredentialSnapshot resolve() {
    return resolve.get();
  }

  @Override
  public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
    Objects.requireNonNull(snapshot, "snapshot");
    if (!pluginId.equals(snapshot.pluginId())
        || !Objects.equals(generation, snapshot.generation())) {
      throw new IllegalArgumentException(
          "credential snapshot does not belong to this plugin scope");
    }
    return store.rejectUsed(ownerUserId, snapshot, error);
  }
}
