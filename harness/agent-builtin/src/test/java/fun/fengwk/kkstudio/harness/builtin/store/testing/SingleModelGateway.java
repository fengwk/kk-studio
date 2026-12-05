package fun.fengwk.kkstudio.harness.builtin.store.testing;

import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;

import java.util.function.Function;

/** 测试专用单模型网关；模型组不是此类测试的有效输入。 */
public abstract class SingleModelGateway implements ModelGateway {
  public static SingleModelGateway of(Function<Execution, Admission> admit) {
    return new SingleModelGateway() {
      @Override
      public Admission admit(Execution execution) {
        return admit.apply(execution);
      }
    };
  }
}
