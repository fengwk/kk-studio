package fun.fengwk.kkstudio.harness.model.provider;

/** 按连接配置创建模型调用入口。 */
@FunctionalInterface
public interface ModelProviderFactory {
  /**
   * @param credential 凭据；{@code null} 或空白表示匿名请求
   * @throws IllegalArgumentException 端点地址不合法
   */
  ModelProvider create(ProviderDescriptor descriptor, String credential);
}
