package fun.fengwk.kkstudio.work;

import java.util.UUID;

/** 在 claim 的物理事务内查询当前节点可服务的环境；实现不得开启独立事务。 */
@FunctionalInterface
public interface ServiceableEnvironments {
  UUID[] find();
}
