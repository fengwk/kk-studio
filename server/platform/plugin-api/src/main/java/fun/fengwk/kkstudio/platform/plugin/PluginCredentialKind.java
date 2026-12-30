package fun.fengwk.kkstudio.platform.plugin;

import java.util.Objects;

/**
 * 凭据的认证策略种类：决定凭据生命周期与是否自动刷新，与路由 {@code region} 分离。
 *
 * <p>取值封闭且只对应既有可持凭据的认证形态：{@link #STATIC_KEY} 对应 {@link PluginAuthSpec.StaticKey}（无区域、过期或刷新）， {@link
 * #INTERACTIVE} 对应 {@link PluginAuthSpec.Interactive}（固定候选区域与过期、刷新时刻）。{@link PluginAuthSpec.None}
 * 不签发凭据。
 */
public enum PluginCredentialKind {
  STATIC_KEY,
  INTERACTIVE;

  /** 由安装期认证声明推导凭据策略；{@link PluginAuthSpec.None} 不持有凭据，直接拒绝。 */
  public static PluginCredentialKind from(PluginAuthSpec authSpec) {
    Objects.requireNonNull(authSpec, "authSpec");
    return switch (authSpec) {
      case PluginAuthSpec.StaticKey ignored -> STATIC_KEY;
      case PluginAuthSpec.Interactive ignored -> INTERACTIVE;
      case PluginAuthSpec.None ignored -> throw new IllegalArgumentException(
          "None authentication does not issue credentials");
    };
  }
}
