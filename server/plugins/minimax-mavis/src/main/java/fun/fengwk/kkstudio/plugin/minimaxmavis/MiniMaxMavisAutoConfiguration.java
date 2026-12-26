package fun.fengwk.kkstudio.plugin.minimaxmavis;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;

import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;

/**
 * MiniMax Mavis Plugin 的唯一装配入口，由 {@code AutoConfiguration.imports} 声明。
 *
 * <p>这是「插件是否安装」的唯一开关：本 JAR 在 classpath 上（web 的 runtime dependency 决定），就出现 Plugin 安装定义；把它从依赖里去掉并重新
 * 构建，安装定义与其无状态认证依赖全部消失。
 *
 * <p>启动期只注册协议客户端与安装期定义等无状态 bean，不访问 Mavis、不解析凭据。模型工具与 capability 缓存都不是容器 bean，而由 {@link
 * MiniMaxMavisPlugin#configure} 按一次配置装配并归实例所有；仅当配置 {@code enabled=true} 时实例贡献 {@link
 * MavisCapability} 声明的全部模型工具，停用时贡献 0 个。
 */
@AutoConfiguration
public class MiniMaxMavisAutoConfiguration {

  @Bean
  public MavisHttpTransport mavisHttpTransport(PluginHttpClient pluginHttpClient) {
    return new MavisHttpTransport(pluginHttpClient);
  }

  @Bean
  public MavisClient mavisClient(MavisHttpTransport mavisHttpTransport) {
    return new MavisClient(mavisHttpTransport);
  }

  @Bean
  public MiniMaxMavisAuthHandler mavisAuthHandler(MavisClient mavisClient) {
    return new MiniMaxMavisAuthHandler(mavisClient);
  }

  @Bean
  public MiniMaxMavisCredentialRefresher mavisCredentialRefresher(MavisClient mavisClient) {
    return new MiniMaxMavisCredentialRefresher(mavisClient);
  }

  @Bean
  public MiniMaxMavisPlugin mavisPlugin(
      MavisClient mavisClient,
      MiniMaxMavisAuthHandler mavisAuthHandler,
      MiniMaxMavisCredentialRefresher mavisCredentialRefresher) {
    return new MiniMaxMavisPlugin(mavisClient, mavisAuthHandler, mavisCredentialRefresher);
  }
}
