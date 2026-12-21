package fun.fengwk.kkstudio.harness.contributor.api;

/**
 * 受信任的 build-time 贡献者单元：声明自身 descriptor 并通过 {@link HarnessRegistrar} 贡献能力。
 *
 * <p>Contributor 是 classpath 构建期单元，不是运行时安装物；通过 {@link HarnessRegistrar} 注册工具与自定义状态类型。贡献在 {@link
 * HarnessCatalog} 冻结前完成并校验。
 */
public interface HarnessContributor {

  ContributorDescriptor descriptor();

  /** 向 registrar 贡献本 contributor 的全部能力；同一 catalog 构建中只调用一次。 */
  void contribute(HarnessRegistrar registrar);
}
