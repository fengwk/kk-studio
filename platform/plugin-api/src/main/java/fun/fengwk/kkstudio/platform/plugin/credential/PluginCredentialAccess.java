package fun.fengwk.kkstudio.platform.plugin.credential;

import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;

/**
 * 单个已安装 Plugin 的凭据访问视图：绑定安装 {@code pluginId}，没有 pluginId 参数。
 *
 * <p>它是 {@link PluginCredentialStore} 的 scoped 投影：Plugin 只能读取自己的凭据快照与作废自己本次已用的快照，拿不到 store 或
 * repository，也无法读写其它 Plugin 的凭据。实现必须拒绝不属于本 Plugin 的快照。
 */
public interface PluginCredentialAccess {

  /**
   * 解析本次调用的凭据。运行期视图每次核验其绑定的所有者、插件、配置修订与凭据代次，只返回同代的当前版本。
   *
   * @throws PluginCredentialUnavailableException 无凭据、配置修订或凭据代次已改变、认证上下文不匹配、刷新在途、需重新登录、结果未知或凭据已过期
   */
  PluginCredentialSnapshot resolve();

  /**
   * 调用期确定性认证拒绝：只把本 Plugin 本次已用的凭据置为 {@code REAUTH_REQUIRED}。
   *
   * @return 是否实际作废了当前行
   * @throws IllegalArgumentException 快照不属于本 Plugin 或此访问视图的凭据代次时
   */
  boolean rejectUsed(PluginCredentialSnapshot snapshot, String error);
}
