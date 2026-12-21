package fun.fengwk.kkstudio.harness.contributor.api;

import java.util.Objects;
import java.util.function.Consumer;

/** 自定义测试贡献者。 */
public final class TestHarnessContributors {
  private TestHarnessContributors() {}

  /** 便捷工厂：以 descriptor 与贡献回调构造 contributor。 */
  public static HarnessContributor of(
      ContributorDescriptor descriptor, Consumer<HarnessRegistrar> contributor) {
    Objects.requireNonNull(descriptor, "descriptor");
    Objects.requireNonNull(contributor, "contributor");
    return new HarnessContributor() {
      @Override
      public ContributorDescriptor descriptor() {
        return descriptor;
      }

      @Override
      public void contribute(HarnessRegistrar registrar) {
        contributor.accept(registrar);
      }
    };
  }
}
