package fun.fengwk.kkstudio.harness.builtin.port.store;

import java.time.Instant;
import java.util.Optional;

/** 目录侧的模型组冷却能力，与调用方共享事务，不属于 Builtin 私表。 */
public interface ModelGroupCooldowns {

  /** 只读已提交的冷却状态，不获取目录行锁。 */
  boolean isCooling(
      String groupName, long groupVersion, String memberModelName, String memberVariant);

  /** 在进入 Harness 锁序前取得组资产和成员边；组不存在或版本已变时无写入资格。 */
  Optional<Guard> lock(
      String groupName, long groupVersion, String memberModelName, String memberVariant);

  /** 只对已锁定的成员与版本写入，同一事务内生效。 */
  interface Guard {
    void freeze(Instant cooldownUntil);
  }
}
