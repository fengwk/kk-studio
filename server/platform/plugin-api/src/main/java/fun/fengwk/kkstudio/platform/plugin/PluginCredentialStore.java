package fun.fengwk.kkstudio.platform.plugin;

/** 宿主唯一的凭据读取端口；不经 {@link fun.fengwk.kkstudio.platform.plugin.PluginContext} 交给插件。 */
public interface PluginCredentialStore {

  /** 创建绑定该所有者、插件配置 revision 与凭据 generation 的调用期访问视图。 */
  PluginCredentialAccess scope(Long ownerUserId, Plugin plugin, PluginConfig config);

  /** 远端确定性拒绝本次已用凭据时作废它；以所有者、快照代号和版本做 CAS。 */
  boolean rejectUsed(Long ownerUserId, PluginCredentialSnapshot snapshot, String error);
}
